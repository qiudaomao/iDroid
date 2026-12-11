// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio link (kernel/hostlink.h): what the phone's speaker
 * plays, played on this device. The link is up once the phone's audio server is, and sends
 * samples only while something plays there. Reconnects for as long as it runs.
 */
final class AudioLink {
    private static final String TAG = "AudioLink";
    private static final int FORMAT = 0x55414449;  // 'IDAU'
    private static final int IDLE_TIMEOUT_MS = 1500;

    private final AudioManager audioManager;
    private volatile boolean running = true;
    private boolean started;
    private int port = PanelLink.PORT + 1;
    private volatile Socket socket;
    private Thread thread;

    AudioLink(Context context) {
        this.audioManager = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    void stop() {
        Socket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    /** Reads one full packet, returning false if the peer stayed silent for IDLE_TIMEOUT_MS on a boundary. */
    private boolean readPacket(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            try {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) throw new EOFException();
                off += n;
            } catch (SocketTimeoutException e) {
                if (off == 0) return false;
                if (!running) throw e;
            }
        }
        return true;
    }

    private static int peakAmplitude(byte[] pcm) {
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int a = s < 0 ? -s : s;
            if (a > peak) peak = a;
        }
        return peak;
    }

    private void run() {
        byte[] header = new byte[16];
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        AudioFocusRequest focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(change -> { })
                .build();
        while (running) {
            AudioTrack track = null;
            boolean hasFocus = false;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);  // the port after the panel's
                s.setTcpNoDelay(true);
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                InputStream rawIn = s.getInputStream();
                DataInputStream in = new DataInputStream(rawIn);
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || bits != 16 || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                Log.i(TAG, "connected: " + rate + " Hz, " + channels + " ch, " + bits + " bit");
                // Block indefinitely while silent (zero timer wakeups); arm IDLE_TIMEOUT_MS only while streaming.
                s.setSoTimeout(0);
                int frame = channels * 2;
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int tenth = rate / 10 * frame;  // bytes in 100 ms
                track = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(2 * tenth,
                                AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                byte[] samples = new byte[tenth / 10];  // 10 ms
                final int target = rate * 8 / 100;      // frames the track should have ahead: 80 ms
                byte[] cushion = new byte[target * frame];  // that much silence
                boolean active = false;
                float level = 0;                        // frames it has, averaged over half a second
                int written = 0;                        // frames given to it (wraps, as its position does)
                int playing = rate;                     // the rate it plays at
                boolean loggedAudio = false;
                while (running) {
                    if (!readPacket(rawIn, samples)) {
                        if (active) {
                            active = false;
                            track.pause();
                            track.flush();
                            if (playing != rate) {
                                track.setPlaybackRate(rate);
                                playing = rate;
                            }
                            if (hasFocus && audioManager != null) {
                                audioManager.abandonAudioFocusRequest(focusReq);
                                hasFocus = false;
                            }
                            s.setSoTimeout(0);
                            level = 0;
                        }
                        continue;
                    }
                    if (!active) {
                        s.setSoTimeout(IDLE_TIMEOUT_MS);
                        if (!hasFocus && audioManager != null) {
                            audioManager.requestAudioFocus(focusReq);
                            hasFocus = true;
                        }
                        if (playing != rate) {
                            track.setPlaybackRate(rate);
                            playing = rate;
                        }
                        track.play();
                        active = true;
                        written = track.getPlaybackHeadPosition();
                        level = 0;
                        loggedAudio = false;
                    }
                    if (!loggedAudio) {
                        int peak = peakAmplitude(samples);
                        if (peak > 0) {
                            loggedAudio = true;
                            int vol = audioManager != null
                                    ? audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) : -1;
                            int maxVol = audioManager != null
                                    ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : -1;
                            Log.i(TAG, "streaming audio (peak=" + peak + ", STREAM_MUSIC=" + vol + "/" + maxVol + ")");
                        }
                    }
                    int ahead = written - track.getPlaybackHeadPosition();
                    if (ahead <= 0) {
                        // Sound starts, or the track ran dry: samples arrive a cycle of the
                        // phone's mixer at a time and not evenly, so the track gets a head
                        // start, or it would run dry at every late cycle from here on.
                        written += Math.max(0, track.write(cushion, 0, cushion.length)) / frame;
                        level = target;
                    } else if (ahead * frame + rawIn.available() > 3 * tenth) {
                        // Far behind (the track was held up): what is over 100 ms is lost,
                        // rather than the sound staying late.
                        int avail = rawIn.available();
                        int skip = Math.min(avail, ahead * frame + avail - tenth);
                        skip -= skip % frame;
                        while (skip > 0) {
                            int n = rawIn.read(samples, 0, Math.min(skip, samples.length));
                            if (n <= 0) break;
                            skip -= n;
                        }
                    }
                    // The phone's clock and this device's are not one (the emulator's differ
                    // by a thousandth): the track plays up to half a percent slower or
                    // faster, as it has less or more ahead than it should.
                    level += (ahead - level) / 50;
                    float off = Math.max(-1, Math.min(1, (level - target) / target));
                    int now = rate + Math.round(off * 10) * rate / 2000;
                    if (now != playing) {
                        track.setPlaybackRate(now);
                        playing = now;
                    }
                    int w = track.write(samples, 0, samples.length);
                    if (w < 0) throw new IOException("AudioTrack: " + w);
                    written += w / frame;
                }
            } catch (IOException | RuntimeException e) {
                if (running && !(e instanceof java.net.ConnectException))
                    Log.w(TAG, "audio link reset: " + e.getMessage());
            } finally {
                synchronized (this) {
                    socket = null;
                }
                if (track != null) track.release();
                if (hasFocus && audioManager != null) audioManager.abandonAudioFocusRequest(focusReq);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
