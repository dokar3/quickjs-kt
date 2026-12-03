#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#if defined(__SSE2__) || defined(_M_X64) || (defined(_M_IX86_FP) && _M_IX86_FP >= 2)
#include <emmintrin.h>
#define QJS_JNI_USE_SSE2 1
#elif defined(__ARM_NEON) || defined(__ARM_NEON__) || defined(__aarch64__)
#include <arm_neon.h>
#define QJS_JNI_USE_NEON 1
#endif

#if defined(__GNUC__) || defined(__clang__)
#define QJS_JNI_NOINLINE __attribute__((noinline))
#elif defined(_MSC_VER)
#define QJS_JNI_NOINLINE __declspec(noinline)
#else
#define QJS_JNI_NOINLINE
#endif

#include "jni_string_util.h"

#define UTF16_CHUNK_LEN 4096
#define SMALL_UTF16_LEN 512
#define PROBE_UTF16_LEN 512
#define STACK_UTF16_LEN 1024

/** Raises OutOfMemoryError after a native allocation failure if no exception is pending. */
static void throw_out_of_memory(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        return;
    }
    jclass error_class = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
    if (error_class != NULL) {
        (*env)->ThrowNew(env, error_class, "Cannot allocate JNI string conversion buffer.");
        (*env)->DeleteLocalRef(env, error_class);
    }
}

/**
 * Encodes a complete UTF-16 slice (never ending mid-surrogate-pair unless unpaired)
 * into UTF-8/WTF-8. Caller must guarantee dst has at least len * 3 bytes available.
 */
static size_t encode_utf16_to_utf8(const jchar *src, size_t len, char *dst) {
    const jchar *p = src;
    const jchar *end = src + len;
    char *out = dst;

#if defined(QJS_JNI_USE_SSE2)
    const __m128i ascii_mask = _mm_set1_epi16((short) 0xFF80);
    const __m128i zero = _mm_setzero_si128();
#elif defined(QJS_JNI_USE_NEON) && !defined(__aarch64__)
    const uint16x8_t neon_ascii_mask = vdupq_n_u16(0xFF80);
#endif

    while (p < end) {
        /* Fast SIMD / SWAR ASCII run when starting on an ASCII code unit */
        if (*p < 0x80) {
#if defined(QJS_JNI_USE_SSE2)
            while ((size_t) (end - p) >= 16) {
                __m128i v0 = _mm_loadu_si128((const __m128i *) p);
                __m128i v1 = _mm_loadu_si128((const __m128i *) (p + 8));
                __m128i non_ascii = _mm_and_si128(_mm_or_si128(v0, v1), ascii_mask);
                if (_mm_movemask_epi8(_mm_cmpeq_epi8(non_ascii, zero)) != 0xFFFF) {
                    break;
                }
                _mm_storeu_si128((__m128i *) out, _mm_packus_epi16(v0, v1));
                p += 16;
                out += 16;
            }
            if ((size_t) (end - p) >= 8) {
                __m128i v0 = _mm_loadu_si128((const __m128i *) p);
                __m128i non_ascii = _mm_and_si128(v0, ascii_mask);
                if (_mm_movemask_epi8(_mm_cmpeq_epi8(non_ascii, zero)) == 0xFFFF) {
                    __m128i packed = _mm_packus_epi16(v0, zero);
                    _mm_storel_epi64((__m128i *) out, packed);
                    p += 8;
                    out += 8;
                }
            }
#elif defined(QJS_JNI_USE_NEON)
            while ((size_t) (end - p) >= 8) {
                uint16x8_t v = vld1q_u16(p);
#if defined(__aarch64__)
                if (vmaxvq_u16(v) >= 0x80) {
                    break;
                }
#else
                uint64x2_t m = vreinterpretq_u64_u16(vandq_u16(v, neon_ascii_mask));
                if ((vgetq_lane_u64(m, 0) | vgetq_lane_u64(m, 1)) != 0) {
                    break;
                }
#endif
                vst1_u8((uint8_t *) out, vmovn_u16(v));
                p += 8;
                out += 8;
            }
#else
            while ((size_t) (end - p) >= 4) {
                uint64_t w;
                memcpy(&w, p, sizeof(w));
                if ((w & 0xFF80FF80FF80FF80ULL) != 0) {
                    break;
                }
                out[0] = (char) p[0];
                out[1] = (char) p[1];
                out[2] = (char) p[2];
                out[3] = (char) p[3];
                p += 4;
                out += 4;
            }
#endif
            /* Drain remaining short ASCII tail (<8 chars) without retrying SIMD */
            while (p < end && *p < 0x80) {
                *out++ = (char) *p++;
            }
            if (p >= end) {
                break;
            }
        }

        uint32_t c = *p++;
        if (c < 0x800) {
            out[0] = (char) (0xC0 | (c >> 6));
            out[1] = (char) (0x80 | (c & 0x3F));
            out += 2;
        } else if (c < 0xD800 || c > 0xDFFF) {
            out[0] = (char) (0xE0 | (c >> 12));
            out[1] = (char) (0x80 | ((c >> 6) & 0x3F));
            out[2] = (char) (0x80 | (c & 0x3F));
            out += 3;
            /* Tight loop for consecutive non-surrogate 3-byte BMP runs (e.g. CJK) */
            while (p < end) {
                uint32_t next = *p;
                if (next < 0x800 || (next >= 0xD800 && next <= 0xDFFF)) {
                    break;
                }
                p++;
                out[0] = (char) (0xE0 | (next >> 12));
                out[1] = (char) (0x80 | ((next >> 6) & 0x3F));
                out[2] = (char) (0x80 | (next & 0x3F));
                out += 3;
            }
        } else if (c <= 0xDBFF && p < end && *p >= 0xDC00 && *p <= 0xDFFF) {
            uint32_t low = *p++;
            uint32_t cp = 0x10000 + ((c - 0xD800) << 10) + (low - 0xDC00);
            out[0] = (char) (0xF0 | (cp >> 18));
            out[1] = (char) (0x80 | ((cp >> 12) & 0x3F));
            out[2] = (char) (0x80 | ((cp >> 6) & 0x3F));
            out[3] = (char) (0x80 | (cp & 0x3F));
            out += 4;
        } else {
            /* Unpaired surrogate preserved as 3-byte WTF-8 */
            out[0] = (char) (0xE0 | (c >> 12));
            out[1] = (char) (0x80 | ((c >> 6) & 0x3F));
            out[2] = (char) (0x80 | (c & 0x3F));
            out += 3;
        }
    }

    return (size_t) (out - dst);
}

/**
 * Streaming path for strings larger than SMALL_UTF16_LEN. Kept out-of-line so the
 * entry/short-string fast path in jni_string_to_utf8() stays under a single 4 KiB stack page.
 */
static QJS_JNI_NOINLINE int jni_string_to_utf8_large(
        JNIEnv *env,
        jstring value,
        jsize utf16_length,
        JniUtf8String *result) {
    /*
     * Probe the first PROBE_UTF16_LEN code units on stack to estimate the expansion
     * factor (1x ASCII, ~1.4x mixed, 3x CJK), then stream 4K L1-resident GetStringRegion
     * chunks directly into the output buffer.
     */
    jchar chunk_u16[UTF16_CHUNK_LEN];
    char scratch_u8[PROBE_UTF16_LEN * 3];

    jsize first_len = PROBE_UTF16_LEN;
    (*env)->GetStringRegion(env, value, 0, first_len, chunk_u16);
    if (chunk_u16[first_len - 1] >= 0xD800 && chunk_u16[first_len - 1] <= 0xDBFF) {
        first_len--;
    }
    size_t first_out = encode_utf16_to_utf8(chunk_u16, (size_t) first_len, scratch_u8);

    size_t max_capacity = (size_t) utf16_length * 3 + 1;
    size_t capacity;
    if (first_out == (size_t) first_len) {
        capacity = (size_t) utf16_length + 1;
    } else if (first_out >= (size_t) first_len * 3 - 4) {
        capacity = max_capacity;
    } else {
        size_t est = (size_t) (((uint64_t) utf16_length * first_out) / (uint64_t) first_len);
        size_t headroom = (size_t) utf16_length / 8 + 64;
        capacity = (headroom < max_capacity && est <= max_capacity - headroom)
            ? (est + headroom)
            : max_capacity;
        if (capacity < first_out + 64) {
            capacity = first_out + 64;
        }
        if (capacity > max_capacity) {
            capacity = max_capacity;
        }
    }

    char *utf8 = (char *) malloc(capacity);
    if (utf8 == NULL) {
        throw_out_of_memory(env);
        return 0;
    }
    memcpy(utf8, scratch_u8, first_out);
    size_t output_length = first_out;
    jsize offset = first_len;

    while (offset < utf16_length) {
        jsize remaining = utf16_length - offset;
        jsize chunk_len = remaining > UTF16_CHUNK_LEN ? UTF16_CHUNK_LEN : remaining;
        (*env)->GetStringRegion(env, value, offset, chunk_len, chunk_u16);
        if (offset + chunk_len < utf16_length &&
            chunk_u16[chunk_len - 1] >= 0xD800 &&
            chunk_u16[chunk_len - 1] <= 0xDBFF) {
            chunk_len--;
        }

        size_t chunk_max = (size_t) chunk_len * 3;
        if (output_length + chunk_max + 1 <= capacity) {
            /* Direct write when worst-case chunk output fits in remaining capacity */
            output_length += encode_utf16_to_utf8(chunk_u16, (size_t) chunk_len, utf8 + output_length);
        } else {
            /*
             * Encode in PROBE_UTF16_LEN slices via stack scratch_u8 so pure-ASCII or
             * tightly-sized buffers never trigger spurious reallocs near the tail.
             */
            jsize pos = 0;
            while (pos < chunk_len) {
                jsize sub = chunk_len - pos;
                if (sub > PROBE_UTF16_LEN) {
                    sub = PROBE_UTF16_LEN;
                    if (chunk_u16[pos + sub - 1] >= 0xD800 && chunk_u16[pos + sub - 1] <= 0xDBFF) {
                        sub--;
                    }
                }
                size_t sub_out = encode_utf16_to_utf8(chunk_u16 + pos, (size_t) sub, scratch_u8);
                if (output_length + sub_out + 1 > capacity) {
                    size_t new_capacity = output_length + (size_t) (utf16_length - offset - pos) * 3 + 1;
                    if (new_capacity > max_capacity) {
                        new_capacity = max_capacity;
                    }
                    char *resized = (char *) realloc(utf8, new_capacity);
                    if (resized == NULL) {
                        free(utf8);
                        throw_out_of_memory(env);
                        return 0;
                    }
                    utf8 = resized;
                    capacity = new_capacity;
                }
                memcpy(utf8 + output_length, scratch_u8, sub_out);
                output_length += sub_out;
                pos += sub;
            }
        }
        offset += chunk_len;
    }

    utf8[output_length] = '\0';
    result->data = utf8;
    result->length = output_length;
    return 1;
}

int jni_string_to_utf8(JNIEnv *env, jstring value, JniUtf8String *result) {
    if (result == NULL) {
        return 0;
    }
    result->data = NULL;
    result->length = 0;
    if (value == NULL) {
        return 0;
    }

    jsize utf16_length = (*env)->GetStringLength(env, value);
    if (utf16_length == 0) {
        char *empty = (char *) malloc(1);
        if (empty == NULL) {
            throw_out_of_memory(env);
            return 0;
        }
        empty[0] = '\0';
        result->data = empty;
        result->length = 0;
        return 1;
    }

    if ((size_t) utf16_length > (SIZE_MAX - 1) / 3) {
        throw_out_of_memory(env);
        return 0;
    }

    if (utf16_length > SMALL_UTF16_LEN) {
        return jni_string_to_utf8_large(env, value, utf16_length, result);
    }

    /* Fast path for short strings: single GetStringRegion + stack encode (<4 KiB frame) + exact malloc */
    jchar small_u16[SMALL_UTF16_LEN];
    char small_u8[SMALL_UTF16_LEN * 3 + 1];
    (*env)->GetStringRegion(env, value, 0, utf16_length, small_u16);
    size_t output_length = encode_utf16_to_utf8(small_u16, (size_t) utf16_length, small_u8);
    char *utf8 = (char *) malloc(output_length + 1);
    if (utf8 == NULL) {
        throw_out_of_memory(env);
        return 0;
    }
    memcpy(utf8, small_u8, output_length);
    utf8[output_length] = '\0';
    result->data = utf8;
    result->length = output_length;
    return 1;
}

void jni_utf8_string_release(JniUtf8String *value) {
    if (value == NULL) {
        return;
    }
    free(value->data);
    value->data = NULL;
    value->length = 0;
}

/**
 * Decodes strict UTF-8/WTF-8 bytes into UTF-16 code units, stopping when either
 * input is exhausted or output buffer [dst, out_end) has no room for the next code point.
 * Updates *in_ptr to the next unconsumed input byte and returns jchars written.
 */
static size_t decode_utf8_to_utf16(
        const uint8_t **in_ptr,
        const uint8_t *end,
        jchar *dst,
        jchar *out_end) {
    const uint8_t *p = *in_ptr;
    jchar *out = dst;

#if defined(QJS_JNI_USE_SSE2)
    const __m128i zero = _mm_setzero_si128();
#endif

    while (p < end && out < out_end) {
        uint8_t b0 = *p;
        if (b0 < 0x80) {
            /* Fast SIMD / SWAR ASCII run */
            size_t avail_in = (size_t) (end - p);
            size_t avail_out = (size_t) (out_end - out);
            const uint8_t *ascii_end = p + (avail_in < avail_out ? avail_in : avail_out);

#if defined(QJS_JNI_USE_SSE2)
            while ((size_t) (ascii_end - p) >= 32) {
                __m128i v0 = _mm_loadu_si128((const __m128i *) p);
                __m128i v1 = _mm_loadu_si128((const __m128i *) (p + 16));
                if (_mm_movemask_epi8(_mm_or_si128(v0, v1)) != 0) {
                    break;
                }
                _mm_storeu_si128((__m128i *) out, _mm_unpacklo_epi8(v0, zero));
                _mm_storeu_si128((__m128i *) (out + 8), _mm_unpackhi_epi8(v0, zero));
                _mm_storeu_si128((__m128i *) (out + 16), _mm_unpacklo_epi8(v1, zero));
                _mm_storeu_si128((__m128i *) (out + 24), _mm_unpackhi_epi8(v1, zero));
                p += 32;
                out += 32;
            }
            if ((size_t) (ascii_end - p) >= 16) {
                __m128i v = _mm_loadu_si128((const __m128i *) p);
                if (_mm_movemask_epi8(v) == 0) {
                    _mm_storeu_si128((__m128i *) out, _mm_unpacklo_epi8(v, zero));
                    _mm_storeu_si128((__m128i *) (out + 8), _mm_unpackhi_epi8(v, zero));
                    p += 16;
                    out += 16;
                }
            }
            if ((size_t) (ascii_end - p) >= 8) {
                __m128i v8 = _mm_loadl_epi64((const __m128i *) p);
                if (_mm_movemask_epi8(v8) == 0) {
                    _mm_storeu_si128((__m128i *) out, _mm_unpacklo_epi8(v8, zero));
                    p += 8;
                    out += 8;
                }
            }
#elif defined(QJS_JNI_USE_NEON)
            while ((size_t) (ascii_end - p) >= 16) {
                uint8x16_t v = vld1q_u8(p);
#if defined(__aarch64__)
                if (vmaxvq_u8(v) >= 0x80) {
                    break;
                }
#else
                uint64x2_t v64 = vreinterpretq_u64_u8(v);
                if (((vgetq_lane_u64(v64, 0) | vgetq_lane_u64(v64, 1)) & 0x8080808080808080ULL) != 0) {
                    break;
                }
#endif
                vst1q_u16(out, vmovl_u8(vget_low_u8(v)));
                vst1q_u16(out + 8, vmovl_u8(vget_high_u8(v)));
                p += 16;
                out += 16;
            }
#else
            while ((size_t) (ascii_end - p) >= 8) {
                uint64_t w;
                memcpy(&w, p, sizeof(w));
                if ((w & 0x8080808080808080ULL) != 0) {
                    break;
                }
                out[0] = p[0];
                out[1] = p[1];
                out[2] = p[2];
                out[3] = p[3];
                out[4] = p[4];
                out[5] = p[5];
                out[6] = p[6];
                out[7] = p[7];
                p += 8;
                out += 8;
            }
#endif
            /* Drain remaining short ASCII tail without retrying SIMD */
            while (p < ascii_end && *p < 0x80) {
                *out++ = *p++;
            }
            if (p >= end || out >= out_end) {
                break;
            }
            b0 = *p;
        }

        if (b0 >= 0xE1 && b0 <= 0xEF) {
            /* Tight loop for 3-byte BMP runs (e.g. CJK); surrogates preserved for WTF-8 */
            do {
                if ((size_t) (end - p) < 3) {
                    *out++ = 0xFFFD;
                    p++;
                    break;
                }
                uint8_t b1 = p[1];
                uint8_t b2 = p[2];
                if ((((b1 ^ 0x80) | (b2 ^ 0x80)) & 0xC0) == 0) {
                    *out++ = (jchar) (((uint32_t) (b0 & 0x0F) << 12) |
                                      ((uint32_t) (b1 & 0x3F) << 6) |
                                      (uint32_t) (b2 & 0x3F));
                    p += 3;
                } else {
                    *out++ = 0xFFFD;
                    p++;
                    break;
                }
                if (p >= end || out >= out_end) {
                    break;
                }
                b0 = *p;
            } while (b0 >= 0xE1 && b0 <= 0xEF);
        } else if (b0 >= 0xC2 && b0 <= 0xDF) {
            if ((size_t) (end - p) >= 2 && (p[1] & 0xC0) == 0x80) {
                *out++ = (jchar) (((uint32_t) (b0 & 0x1F) << 6) | (uint32_t) (p[1] & 0x3F));
                p += 2;
            } else {
                *out++ = 0xFFFD;
                p++;
            }
        } else if (b0 == 0xE0) {
            if ((size_t) (end - p) >= 3 &&
                p[1] >= 0xA0 && p[1] <= 0xBF &&
                (p[2] & 0xC0) == 0x80) {
                *out++ = (jchar) (((uint32_t) (p[1] & 0x3F) << 6) | (uint32_t) (p[2] & 0x3F));
                p += 3;
            } else {
                *out++ = 0xFFFD;
                p++;
            }
        } else if (b0 >= 0xF0 && b0 <= 0xF4) {
            if ((size_t) (end - p) >= 4) {
                uint8_t b1 = p[1];
                uint8_t b2 = p[2];
                uint8_t b3 = p[3];
                int valid_cont = ((((b1 ^ 0x80) | (b2 ^ 0x80) | (b3 ^ 0x80)) & 0xC0) == 0);
                int valid_range = (b0 != 0xF0 || b1 >= 0x90) && (b0 != 0xF4 || b1 <= 0x8F);
                if (valid_cont && valid_range) {
                    if ((size_t) (out_end - out) < 2) {
                        break;
                    }
                    uint32_t cp = (((uint32_t) (b0 & 0x07) << 18) |
                                   ((uint32_t) (b1 & 0x3F) << 12) |
                                   ((uint32_t) (b2 & 0x3F) << 6) |
                                   (uint32_t) (b3 & 0x3F)) - 0x10000;
                    out[0] = (jchar) (0xD800 + (cp >> 10));
                    out[1] = (jchar) (0xDC00 + (cp & 0x3FF));
                    out += 2;
                    p += 4;
                } else {
                    *out++ = 0xFFFD;
                    p++;
                }
            } else {
                *out++ = 0xFFFD;
                p++;
            }
        } else {
            *out++ = 0xFFFD;
            p++;
        }
    }

    *in_ptr = p;
    return (size_t) (out - dst);
}

jstring jni_string_from_utf8(JNIEnv *env, const char *value, size_t length) {
    if (value == NULL) {
        return NULL;
    }
    if (length > INT_MAX) {
        throw_out_of_memory(env);
        return NULL;
    }
    if (length == 0) {
        const jchar empty = 0;
        return (*env)->NewString(env, &empty, 0);
    }

    const uint8_t *p = (const uint8_t *) value;
    const uint8_t *end = p + length;

    /*
     * Decode the prefix onto the stack first:
     * - If the entire string fits in STACK_UTF16_LEN code units (up to 1 KiB ASCII or
     *   ~3 KiB CJK), skip heap allocation completely.
     * - Otherwise use the observed jchar/byte ratio to size the heap buffer without 3x
     *   over-allocation on non-ASCII strings.
     */
    jchar first_utf16[STACK_UTF16_LEN];
    size_t first_out = decode_utf8_to_utf16(&p, end, first_utf16, first_utf16 + STACK_UTF16_LEN);
    if (p == end) {
        return (*env)->NewString(env, first_utf16, (jsize) first_out);
    }

    if (length > SIZE_MAX / sizeof(jchar)) {
        throw_out_of_memory(env);
        return NULL;
    }

    size_t probe_consumed = (size_t) (p - (const uint8_t *) value);
    size_t capacity;
    if (first_out >= probe_consumed) {
        capacity = length;
    } else {
        size_t est = (size_t) (((uint64_t) length * first_out) / (uint64_t) probe_consumed);
        size_t headroom = length / 16 + 64;
        capacity = (headroom < length && est <= length - headroom) ? (est + headroom) : length;
        if (capacity < first_out + 64) {
            capacity = first_out + 64;
        }
        if (capacity > length) {
            capacity = length;
        }
    }

    jchar *utf16 = (jchar *) malloc(capacity * sizeof(jchar));
    if (utf16 == NULL) {
        throw_out_of_memory(env);
        return NULL;
    }
    memcpy(utf16, first_utf16, first_out * sizeof(jchar));
    size_t output_length = first_out;

    if (capacity < length) {
        output_length += decode_utf8_to_utf16(&p, end, utf16 + output_length, utf16 + capacity);
        if (p < end) {
            jchar *resized = (jchar *) realloc(utf16, length * sizeof(jchar));
            if (resized == NULL) {
                free(utf16);
                throw_out_of_memory(env);
                return NULL;
            }
            utf16 = resized;
            capacity = length;
        }
    }
    if (p < end) {
        output_length += decode_utf8_to_utf16(&p, end, utf16 + output_length, utf16 + capacity);
    }

    jstring result = (*env)->NewString(env, utf16, (jsize) output_length);
    free(utf16);
    return result;
}

jstring jni_string_from_utf8_c_string(JNIEnv *env, const char *value) {
    return value != NULL ? jni_string_from_utf8(env, value, strlen(value)) : NULL;
}
