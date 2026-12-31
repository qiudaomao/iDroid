// SPDX-License-Identifier: GPL-3.0-or-later
#include <arm_neon.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stddef.h>
#include <sys/mman.h>
#include <string.h>
#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#endif

// For source triples a b c, the two destination centres lie at
// a + (b-a)/4 and c + (b-c)/4. Round once per axis.
static inline uint8x16_t blend(uint8x16_t a, uint8x16_t b) {
  return vrhaddq_u8(a, vhaddq_u8(a, b));
}

static inline uint8x16x2_t pair(const uint8_t* row, int uv) {
  uint8x16_t a, b, c;
  if (uv) {
    uint16x8x3_t pixels = vld3q_u16((const uint16_t*)row);
    a = vreinterpretq_u8_u16(pixels.val[0]);
    b = vreinterpretq_u8_u16(pixels.val[1]);
    c = vreinterpretq_u8_u16(pixels.val[2]);
  } else {
    uint8x16x3_t pixels = vld3q_u8(row);
    a = pixels.val[0];
    b = pixels.val[1];
    c = pixels.val[2];
  }
  uint8x16x2_t output = {{blend(a, b), blend(c, b)}};
  return output;
}

static inline void store(uint8_t* dst, uint8x16x2_t a, uint8x16x2_t b, int uv) {
  uint8x16_t left = blend(a.val[0], b.val[0]), right = blend(a.val[1], b.val[1]);
  if (uv) {
    uint16x8x2_t pixels = {{vreinterpretq_u16_u8(left), vreinterpretq_u16_u8(right)}};
    vst2q_u16((uint16_t*)dst, pixels);
  } else {
    uint8x16x2_t pixels = {{left, right}};
    vst2q_u8(dst, pixels);
  }
}

static void scale(uint8_t* dst, const uint8_t* src, int w, int h, int uv) {
  int out = w / 3 * 2;
  for (int y = 0; y < h; y += 3) {
    for (int x = 0; x < w; x += 48) {
      uint8x16x2_t a = pair(src + x, uv);
      uint8x16x2_t b = pair(src + w + x, uv);
      uint8x16x2_t c = pair(src + 2 * w + x, uv);
      store(dst + (x / 3) * 2, a, b, uv);
      store(dst + out + (x / 3) * 2, c, b, uv);
    }
    dst += 2 * out;
    src += 3 * w;
  }
}

// Convert between full range and video range (420v/x420) with exact integer rounding
// matching AvcProtocol. range_mode: 0 = copy, 1 = full->video, 2 = video->full.
static inline uint16_t video_to_full10(uint16_t input, int chroma) {
  const unsigned span = chroma ? 896u : 876u;
  const unsigned half = chroma ? 448u : 438u;
  unsigned v = input >> 6;
  if (v <= 64u) return 0;
  if (v >= 64u + span) return (uint16_t)(1023u << 6);
  return (uint16_t)((((v - 64u) * 1023u + half) / span) << 6);
}

static inline uint8_t video_to_full8(uint8_t input, int chroma) {
  const unsigned span = chroma ? 224u : 219u;
  const unsigned half = chroma ? 112u : 109u;
  unsigned v = input;
  if (v <= 16u) return 0;
  if (v >= 16u + span) return 255u;
  return (uint8_t)(((v - 16u) * 255u + half) / span);
}

static inline void video_row(uint8_t* dst, const uint8_t* src, size_t bytes,
    int ten, int range_mode, int chroma) {
  if (range_mode == 0) {
    memcpy(dst, src, bytes);
  } else if (range_mode == 1) {
    if (ten) {
      const unsigned span = chroma ? 896u : 876u;
      for (size_t i = 0; i < bytes; i += 2) {
        uint16_t input, output;
        memcpy(&input, src + i, 2);
        output = (uint16_t)((64u + ((input >> 6) * span + 511u) / 1023u) << 6);
        memcpy(dst + i, &output, 2);
      }
    } else {
      const unsigned span = chroma ? 224u : 219u;
      for (size_t i = 0; i < bytes; i++)
        dst[i] = (uint8_t)(16u + (src[i] * span + 127u) / 255u);
    }
  } else {
    if (ten) {
      for (size_t i = 0; i < bytes; i += 2) {
        uint16_t input, output;
        memcpy(&input, src + i, 2);
        output = video_to_full10(input, chroma);
        memcpy(dst + i, &output, 2);
      }
    } else {
      for (size_t i = 0; i < bytes; i++)
        dst[i] = video_to_full8(src[i], chroma);
    }
  }
}

static inline uint16_t scale_chroma10(uint16_t input) {
  return (uint16_t)((64u + ((input >> 6) * 896u + 511u) / 1023u) << 6);
}

static inline uint8_t scale_chroma8(uint8_t input) {
  return (uint8_t)(16u + (input * 224u + 127u) / 255u);
}

enum { PACK_WORKERS = 3, PACK_THREADS = PACK_WORKERS + 1 };

struct PackJob {
  uint8_t* out;
  const uint8_t *py, *pu, *pv;
  int offset, ry, ru, rv, w, h, unit, row, ten, full, interleaved, uv_step;
};

static inline uint16_t convert_chroma10(uint16_t input, int range_mode) {
  if (range_mode == 1) return scale_chroma10(input);
  if (range_mode == 2) return video_to_full10(input, 1);
  return input;
}

static inline uint8_t convert_chroma8(uint8_t input, int range_mode) {
  if (range_mode == 1) return scale_chroma8(input);
  if (range_mode == 2) return video_to_full8(input, 1);
  return input;
}

static void pack_band(const struct PackJob* j, int tid, int threads) {
  const int y0 = (j->h * tid) / threads;
  const int y1 = (j->h * (tid + 1)) / threads;
  uint8_t* dst_y = j->out + (size_t)y0 * (size_t)j->row;
  if (j->ry == j->row) {
    video_row(dst_y, j->py + (size_t)y0 * (size_t)j->row, (size_t)(y1 - y0) * (size_t)j->row, j->ten, j->full, 0);
  } else {
    for (int i = y0; i < y1; i++) {
      video_row(dst_y, j->py + (size_t)i * (size_t)j->ry, (size_t)j->row, j->ten, j->full, 0);
      dst_y += j->row;
    }
  }
  const int ch = j->h / 2;
  const int c0 = (ch * tid) / threads;
  const int c1 = (ch * (tid + 1)) / threads;
  if (c0 >= c1) return;
  uint8_t* dst = j->out + (size_t)j->offset + (size_t)c0 * (size_t)j->row;
  if (j->uv_step > 0) {
    const int pairs = j->w / 2;
    const size_t step = (size_t)j->uv_step;
    for (int i = c0; i < c1; i++) {
      const uint8_t* su = j->pu + (size_t)i * (size_t)j->ru;
      const uint8_t* sv = j->pv + (size_t)i * (size_t)j->rv;
      if (j->ten) {
        for (int x = 0; x < pairs; x++) {
          uint16_t u16, v16;
          memcpy(&u16, su + (size_t)x * step, 2);
          memcpy(&v16, sv + (size_t)x * step, 2);
          if (j->full) {
            u16 = convert_chroma10(u16, j->full);
            v16 = convert_chroma10(v16, j->full);
          }
          memcpy(dst + (size_t)x * 4, &u16, 2);
          memcpy(dst + (size_t)x * 4 + 2, &v16, 2);
        }
      } else {
        for (int x = 0; x < pairs; x++) {
          uint8_t u8 = su[(size_t)x * step];
          uint8_t v8 = sv[(size_t)x * step];
          if (j->full) {
            u8 = convert_chroma8(u8, j->full);
            v8 = convert_chroma8(v8, j->full);
          }
          dst[(size_t)x * 2] = u8;
          dst[(size_t)x * 2 + 1] = v8;
        }
      }
      dst += j->row;
    }
  } else if (j->interleaved && j->ru == j->row) {
    if (c1 == ch) {
      const size_t bulk = (size_t)(c1 - c0) * (size_t)j->row - (size_t)j->unit;
      video_row(dst, j->pu + (size_t)c0 * (size_t)j->row, bulk, j->ten, j->full, 1);
      video_row(dst + bulk, j->pv + (size_t)(ch - 1) * (size_t)j->rv + (size_t)(j->row - 2 * j->unit),
                (size_t)j->unit, j->ten, j->full, 1);
    } else {
      video_row(dst, j->pu + (size_t)c0 * (size_t)j->row, (size_t)(c1 - c0) * (size_t)j->row, j->ten, j->full, 1);
    }
  } else if (j->interleaved) {
    for (int i = c0; i < c1; i++) {
      if (i + 1 < ch) {
        video_row(dst, j->pu + (size_t)i * (size_t)j->ru, (size_t)j->row, j->ten, j->full, 1);
      } else {
        video_row(dst, j->pu + (size_t)i * (size_t)j->ru, (size_t)(j->row - j->unit), j->ten, j->full, 1);
        video_row(dst + j->row - j->unit, j->pv + (size_t)i * (size_t)j->rv + (size_t)(j->row - 2 * j->unit),
                  (size_t)j->unit, j->ten, j->full, 1);
      }
      dst += j->row;
    }
  } else {
    for (int i = c0; i < c1; i++) {
      video_row(dst, j->pu + (size_t)i * (size_t)j->ru, (size_t)(j->row - j->unit), j->ten, j->full, 1);
      video_row(dst + j->row - j->unit, j->pv + (size_t)i * (size_t)j->rv + (size_t)(j->row - 2 * j->unit),
                (size_t)j->unit, j->ten, j->full, 1);
      dst += j->row;
    }
  }
}

static pthread_mutex_t g_pack_call_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_pack_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_pack_start = PTHREAD_COND_INITIALIZER;
static pthread_cond_t g_pack_done = PTHREAD_COND_INITIALIZER;
static int g_pack_workers_ready = 0;
static int g_pack_stop = 0;
static uint64_t g_pack_gen = 0;
static int g_pack_remaining = 0;
static struct PackJob g_pack_job;

static void* pack_worker_main(void* arg) {
  const int tid = (int)(intptr_t)arg;
  uint64_t seen = 0;
  pthread_mutex_lock(&g_pack_mu);
  for (;;) {
    while (g_pack_gen == seen && !g_pack_stop) pthread_cond_wait(&g_pack_start, &g_pack_mu);
    if (g_pack_stop) {
      pthread_mutex_unlock(&g_pack_mu);
      return NULL;
    }
    seen = g_pack_gen;
    struct PackJob job = g_pack_job;
    pthread_mutex_unlock(&g_pack_mu);
    pack_band(&job, tid, PACK_THREADS);
    pthread_mutex_lock(&g_pack_mu);
    if (--g_pack_remaining == 0) pthread_cond_signal(&g_pack_done);
  }
  return NULL;
}

static int ensure_pack_workers(void) {
  if (g_pack_workers_ready != 0) return g_pack_workers_ready > 0;
  pthread_t threads[PACK_WORKERS];
  int created = 0;
  for (int i = 0; i < PACK_WORKERS; i++) {
    if (pthread_create(&threads[i], NULL, pack_worker_main, (void*)(intptr_t)(i + 1)) != 0) {
      pthread_mutex_lock(&g_pack_mu);
      g_pack_stop = 1;
      pthread_cond_broadcast(&g_pack_start);
      pthread_mutex_unlock(&g_pack_mu);
      for (int j = 0; j < created; j++) pthread_join(threads[j], NULL);
      pthread_mutex_lock(&g_pack_mu);
      g_pack_stop = 0;
      pthread_mutex_unlock(&g_pack_mu);
      g_pack_workers_ready = -1;
      return 0;
    }
    created++;
  }
  for (int i = 0; i < PACK_WORKERS; i++) pthread_detach(threads[i]);
  g_pack_workers_ready = 1;
  return 1;
}

static void run_pack_job(const struct PackJob* job, int size) {
  if (size >= 2 * 1024 * 1024 && pthread_mutex_trylock(&g_pack_call_mu) == 0) {
    if (ensure_pack_workers()) {
      pthread_mutex_lock(&g_pack_mu);
      g_pack_job = *job;
      g_pack_remaining = PACK_WORKERS;
      ++g_pack_gen;
      pthread_cond_broadcast(&g_pack_start);
      pthread_mutex_unlock(&g_pack_mu);
      pack_band(job, 0, PACK_THREADS);
      pthread_mutex_lock(&g_pack_mu);
      while (g_pack_remaining > 0) pthread_cond_wait(&g_pack_done, &g_pack_mu);
      pthread_mutex_unlock(&g_pack_mu);
      pthread_mutex_unlock(&g_pack_call_mu);
      return;
    }
    pthread_mutex_unlock(&g_pack_call_mu);
  }
  pack_band(job, 0, 1);
}

// The caller passes slices starting at the crop. Only the final Cr sample in
// each row needs its own view, since the Cb buffer can end before that sample.
JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_AvcProtocol_packNativeRange(JNIEnv* env, jclass type,
    jobject dst, jint offset, jobject y, jint ry, jobject u, jint ru, jobject v, jint rv,
    jint w, jint h, jboolean ten, jint rangeMode) {
  (void)type;
  if (rangeMode < 0 || rangeMode > 2 || w <= 0 || h <= 0 || w > 4096 || h > 4096 || ((w | h) & 1))
    return JNI_FALSE;
  const int unit = ten ? 2 : 1, row = w * unit, size = row * h;
  if (ry < row || ru < row || rv < row || offset < size ||
      (*env)->GetDirectBufferCapacity(env, dst) < (jlong)offset + size / 2 ||
      (*env)->GetDirectBufferCapacity(env, y) < (jlong)(h - 1) * ry + row ||
      (*env)->GetDirectBufferCapacity(env, u) < (jlong)(h / 2 - 1) * ru + row - unit ||
      (*env)->GetDirectBufferCapacity(env, v) < (jlong)(h / 2 - 1) * rv + row - unit)
    return JNI_FALSE;
  uint8_t* out = (*env)->GetDirectBufferAddress(env, dst);
  const uint8_t* py = (*env)->GetDirectBufferAddress(env, y);
  const uint8_t* pu = (*env)->GetDirectBufferAddress(env, u);
  const uint8_t* pv = (*env)->GetDirectBufferAddress(env, v);
  if (!out || !py || !pu || !pv) return JNI_FALSE;
  struct PackJob job = {out, py, pu, pv, offset, ry, ru, rv, w, h, unit, row, ten ? 1 : 0, rangeMode,
                        (pv == pu + unit && ru == rv) ? 1 : 0, 0};
  run_pack_job(&job, size);
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_AvcProtocol_packNative(JNIEnv* env, jclass type,
    jobject dst, jint offset, jobject y, jint ry, jobject u, jint ru, jobject v, jint rv,
    jint w, jint h, jboolean ten, jboolean full) {
  return Java_dev_idroid_panel_AvcProtocol_packNativeRange(
      env, type, dst, offset, y, ry, u, ru, v, rv, w, h, ten, full ? 1 : 0);
}

#ifdef __ANDROID__
static int lock_hw_planes(AHardwareBuffer* ahb, int cropLeft, int cropTop, int w, int h, int ten,
                          struct PackJob* job) {
  const int unit = ten ? 2 : 1, row = w * unit;
  AHardwareBuffer_Desc desc;
  AHardwareBuffer_describe(ahb, &desc);
  if (desc.width < (uint32_t)(cropLeft + w) || desc.height < (uint32_t)(cropTop + h)) {
    __android_log_print(ANDROID_LOG_WARN, "iDroidVideo",
        "packHardwareBuffer: small desc %ux%u fmt=0x%x for crop (%d,%d)+%dx%d",
        desc.width, desc.height, desc.format, cropLeft, cropTop, w, h);
    return 0;
  }
  ARect rect = {cropLeft, cropTop, cropLeft + w, cropTop + h};
  AHardwareBuffer_Planes planes;
  memset(&planes, 0, sizeof(planes));
  int rc = AHardwareBuffer_lockPlanes(ahb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, &rect, &planes);
  if (rc != 0) {
    __android_log_print(ANDROID_LOG_WARN, "iDroidVideo",
        "packHardwareBuffer: lockPlanes failed rc=%d fmt=0x%x usage=0x%llx %ux%u",
        rc, desc.format, (unsigned long long)desc.usage, desc.width, desc.height);
    return 0;
  }
  if (planes.planeCount >= 3 && planes.planes[0].data && planes.planes[1].data && planes.planes[2].data) {
    const AHardwareBuffer_Plane* p0 = &planes.planes[0];
    const AHardwareBuffer_Plane* p1 = &planes.planes[1];
    const AHardwareBuffer_Plane* p2 = &planes.planes[2];
    const uint32_t wantY = (uint32_t)unit;
    const uint32_t minChromaRow = (uint32_t)(w / 2) * p1->pixelStride;
    if (p0->pixelStride == wantY && p1->pixelStride == p2->pixelStride &&
        (p1->pixelStride == wantY || p1->pixelStride == 2 * wantY) &&
        p0->rowStride >= (uint32_t)row && p1->rowStride >= minChromaRow && p2->rowStride >= minChromaRow) {
      if (job) {
        const uint8_t* py = (const uint8_t*)p0->data + (size_t)cropTop * p0->rowStride + (size_t)cropLeft * p0->pixelStride;
        const uint8_t* pu = (const uint8_t*)p1->data + (size_t)(cropTop / 2) * p1->rowStride + (size_t)(cropLeft / 2) * p1->pixelStride;
        const uint8_t* pv = (const uint8_t*)p2->data + (size_t)(cropTop / 2) * p2->rowStride + (size_t)(cropLeft / 2) * p2->pixelStride;
        int uv_step = (p1->pixelStride == 2 * wantY && pv == pu + unit) ? 0 : (int)p1->pixelStride;
        int interleaved = (uv_step == 0 && p1->rowStride == p2->rowStride) ? 1 : 0;
        job->py = py; job->pu = pu; job->pv = pv;
        job->ry = (int)p0->rowStride; job->ru = (int)p1->rowStride; job->rv = (int)p2->rowStride;
        job->w = w; job->h = h; job->unit = unit; job->row = row;
        job->ten = ten; job->interleaved = interleaved; job->uv_step = uv_step;
      }
      return 1;
    }
    __android_log_print(ANDROID_LOG_WARN, "iDroidVideo",
        "packHardwareBuffer: unsupported strides fmt=0x%x ps=%u,%u,%u rs=%u,%u,%u",
        desc.format, p0->pixelStride, p1->pixelStride, p2->pixelStride,
        p0->rowStride, p1->rowStride, p2->rowStride);
  } else {
    __android_log_print(ANDROID_LOG_WARN, "iDroidVideo",
        "packHardwareBuffer: planes=%u fmt=0x%x", planes.planeCount, desc.format);
  }
  AHardwareBuffer_unlock(ahb, NULL);
  return 0;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_VideoFrames_canPackHardwareBuffer(JNIEnv* env, jclass type,
    jobject hbObj, jint cropLeft, jint cropTop, jint w, jint h, jboolean ten) {
  (void)type;
  if (!hbObj || w <= 0 || h <= 0 || w > 4096 || h > 4096 || ((w | h | cropLeft | cropTop) & 1) ||
      cropLeft < 0 || cropTop < 0)
    return JNI_FALSE;
  AHardwareBuffer* ahb = AHardwareBuffer_fromHardwareBuffer(env, hbObj);
  if (!ahb) return JNI_FALSE;
  if (!lock_hw_planes(ahb, cropLeft, cropTop, w, h, ten ? 1 : 0, NULL)) return JNI_FALSE;
  AHardwareBuffer_unlock(ahb, NULL);
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_VideoFrames_packHardwareBufferRange(JNIEnv* env, jclass type,
    jobject dst, jint offset, jobject hbObj, jint cropLeft, jint cropTop,
    jint w, jint h, jboolean ten, jint rangeMode) {
  (void)type;
  if (rangeMode < 0 || rangeMode > 2 || !hbObj || w <= 0 || h <= 0 || w > 4096 || h > 4096 ||
      ((w | h | cropLeft | cropTop) & 1) || cropLeft < 0 || cropTop < 0)
    return JNI_FALSE;
  const int unit = ten ? 2 : 1, row = w * unit, size = row * h;
  if (offset < size || (*env)->GetDirectBufferCapacity(env, dst) < (jlong)offset + size / 2)
    return JNI_FALSE;
  uint8_t* out = (*env)->GetDirectBufferAddress(env, dst);
  if (!out) return JNI_FALSE;
  AHardwareBuffer* ahb = AHardwareBuffer_fromHardwareBuffer(env, hbObj);
  if (!ahb) return JNI_FALSE;
  struct PackJob job;
  memset(&job, 0, sizeof(job));
  if (!lock_hw_planes(ahb, cropLeft, cropTop, w, h, ten ? 1 : 0, &job)) return JNI_FALSE;
  job.out = out;
  job.offset = offset;
  job.full = rangeMode;
  run_pack_job(&job, size);
  AHardwareBuffer_unlock(ahb, NULL);
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_VideoFrames_packHardwareBuffer(JNIEnv* env, jclass type,
    jobject dst, jint offset, jobject hbObj, jint cropLeft, jint cropTop,
    jint w, jint h, jboolean ten, jboolean full) {
  return Java_dev_idroid_panel_VideoFrames_packHardwareBufferRange(
      env, type, dst, offset, hbObj, cropLeft, cropTop, w, h, ten, full ? 1 : 0);
}
#endif
JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_CameraYuv_sameBytes(JNIEnv* env, jclass type,
    jobject a, jint first, jobject b, jint second, jint length) {
  (void)type;
  if (first < 0 || second < 0 || length <= 0 ||
      (*env)->GetDirectBufferCapacity(env, a) < (jlong)first + length ||
      (*env)->GetDirectBufferCapacity(env, b) < (jlong)second + length)
    return JNI_FALSE;
  const uint8_t* u = (*env)->GetDirectBufferAddress(env, a);
  const uint8_t* v = (*env)->GetDirectBufferAddress(env, b);
  if (!u || !v) return JNI_FALSE;
  // Two views of the same decoder memory need no reads at all.
  return u + first == v + second || memcmp(u + first, v + second, (size_t)length) == 0;
}

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_VideoFrames_reduce(JNIEnv* env, jclass type,
    jobject dst, jobject y, jobject u, jobject v, jint w, jint h) {
  (void)type;
  if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || w % 48 || h % 6) return JNI_FALSE;
  uint8_t* planeY = (*env)->GetDirectBufferAddress(env, y);
  uint8_t* planeU = (*env)->GetDirectBufferAddress(env, u);
  uint8_t* planeV = (*env)->GetDirectBufferAddress(env, v);
  uint8_t* out = (*env)->GetDirectBufferAddress(env, dst);
  int source = w * h, luma = w / 3 * 2 * (h / 3 * 2);
  if (!out || !planeY || !planeU || !planeV || ((uintptr_t)planeU & 1) || ((uintptr_t)out & 1) ||
      (*env)->GetDirectBufferCapacity(env, y) < source ||
      (*env)->GetDirectBufferCapacity(env, u) < source / 2 - 1 ||
      (*env)->GetDirectBufferCapacity(env, v) < source / 2 - 1 || planeV != planeU + 1 ||
      (*env)->GetDirectBufferCapacity(env, dst) < luma + luma / 2)
    return JNI_FALSE;
  scale(out, planeY, w, h, 0);
  scale(out + luma, planeU, w, h / 2, 1);
  return JNI_TRUE;
}

JNIEXPORT jobject JNICALL Java_dev_idroid_panel_VideoFrames_map(JNIEnv* e, jclass type, jint fd, jint bytes) {
  (void)type;
  if (fd < 0 || bytes <= 0) return NULL;
  void* p = mmap(NULL, (size_t)bytes, PROT_WRITE | PROT_READ, MAP_SHARED, fd, 0);
  if (p == MAP_FAILED) return NULL;
  jobject result = (*e)->NewDirectByteBuffer(e, p, bytes);
  if (!result) munmap(p, (size_t)bytes);
  return result;
}

JNIEXPORT void JNICALL Java_dev_idroid_panel_VideoFrames_unmap(JNIEnv* e, jclass type, jobject data) {
  (void)type;
  void* p = (*e)->GetDirectBufferAddress(e, data);
  jlong bytes = (*e)->GetDirectBufferCapacity(e, data);
  if (p && bytes > 0) munmap(p, (size_t)bytes);
}
