#include "pch.h"
#include "common.h"
#include "osv_stab.h"
#include "logger.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#if !defined(__ANDROID__)

void OsvStabStart(JavaVM*, jobject, int64_t) {}
void OsvStabStop() {}
void OsvStabNoteTiming(int64_t, int64_t) {}
void OsvStabAnchor(int64_t) {}
bool OsvStabOpeningReady() { return true; }
bool OsvStabMatrix(int64_t, float[16]) { return false; }

#else

namespace {

constexpr float kSmoothMs = 1000.f;
constexpr float kFastMs = 50.f;
constexpr float kMaxVelDeg = 200.f;
constexpr float kResponsiveness = 1.f;
constexpr float kMaxCorrDeg = 10.f;
constexpr int kReadCap = 256 * 1024;
constexpr int kBurstWorkers = 4;

constexpr float kLensA[4] = {-0.0060261087f, 0.0048986990f, -0.7059469223f, 0.7082221508f};

struct Quat {
    float w, x, y, z;
};

Quat qId() { return {1.f, 0.f, 0.f, 0.f}; }

float qDot(Quat a, Quat b) { return a.w * b.w + a.x * b.x + a.y * b.y + a.z * b.z; }

Quat qConj(Quat a) { return {a.w, -a.x, -a.y, -a.z}; }

Quat qMul(Quat a, Quat b) {
    return {a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
            a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
            a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w};
}

Quat qNorm(Quat a) {
    float n = std::sqrt(a.w * a.w + a.x * a.x + a.y * a.y + a.z * a.z);
    if (n < 1e-12f) return qId();
    return {a.w / n, a.x / n, a.y / n, a.z / n};
}

Quat qSlerp(Quat a, Quat b, float t) {
    float d = qDot(a, b);
    if (d < 0.f) {
        b = {-b.w, -b.x, -b.y, -b.z};
        d = -d;
    }
    if (d > 0.9995f) {
        Quat r{a.w + t * (b.w - a.w), a.x + t * (b.x - a.x), a.y + t * (b.y - a.y), a.z + t * (b.z - a.z)};
        return qNorm(r);
    }
    float theta = std::acos(std::min(1.f, std::max(-1.f, d)));
    float s = std::sin(theta);
    float s1 = std::sin((1.f - t) * theta) / s;
    float s2 = std::sin(t * theta) / s;
    return {s1 * a.w + s2 * b.w, s1 * a.x + s2 * b.x, s1 * a.y + s2 * b.y, s1 * a.z + s2 * b.z};
}

void hemisphere(std::vector<Quat>& q) {
    for (size_t i = 1; i < q.size(); i++) {
        if (qDot(q[i], q[i - 1]) < 0.f) q[i] = {-q[i].w, -q[i].x, -q[i].y, -q[i].z};
    }
}

void quatToMatWxyz(Quat q, float r[9]) {
    float x = q.x, y = q.y, z = q.z, w = q.w;
    float xx = x * x, yy = y * y, zz = z * z;
    float xy = x * y, xz = x * z, yz = y * z;
    float wx = w * x, wy = w * y, wz = w * z;
    r[0] = 1.f - 2.f * (yy + zz);
    r[1] = 2.f * (xy - wz);
    r[2] = 2.f * (xz + wy);
    r[3] = 2.f * (xy + wz);
    r[4] = 1.f - 2.f * (xx + zz);
    r[5] = 2.f * (yz - wx);
    r[6] = 2.f * (xz - wy);
    r[7] = 2.f * (yz + wx);
    r[8] = 1.f - 2.f * (xx + yy);
}

void quatToMatXyzw(float x, float y, float z, float w, float r[9]) {
    Quat q{w, x, y, z};
    quatToMatWxyz(qNorm(q), r);
}

void mul3(const float a[9], const float b[9], float o[9]) {
    for (int i = 0; i < 3; i++) {
        for (int j = 0; j < 3; j++) {
            o[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j];
        }
    }
}

void basisFromLens(const float xyzw[4], float c[9]) {
    float q[9];
    quatToMatXyzw(xyzw[0], xyzw[1], xyzw[2], xyzw[3], q);
    const float axis[9] = {-1.f, 0.f, 0.f, 0.f, 0.f, 1.f, 0.f, 1.f, 0.f};
    mul3(axis, q, c);
}

void applyBasis(const float r[9], const float c[9], float o[9]) {
    float t[9], ct[9];
    mul3(c, r, t);
    for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) ct[i * 3 + j] = c[j * 3 + i];
    mul3(t, ct, o);
}

void toCol4(const float r[9], float m[16]) {
    m[0] = r[0];
    m[1] = r[3];
    m[2] = r[6];
    m[3] = 0.f;
    m[4] = r[1];
    m[5] = r[4];
    m[6] = r[7];
    m[7] = 0.f;
    m[8] = r[2];
    m[9] = r[5];
    m[10] = r[8];
    m[11] = 0.f;
    m[12] = m[13] = m[14] = 0.f;
    m[15] = 1.f;
}

float angVel(Quat a, Quat b, float dt) {
    float d = std::min(1.f, std::fabs(qDot(a, b)));
    return (2.f * std::acos(d)) * (180.f / 3.14159265f) / std::max(dt, 1e-6f);
}

std::vector<Quat> smoothQuats(const std::vector<Quat>& quats, float fps) {
    const int n = (int)quats.size();
    if (n < 2 || fps <= 0.f) return quats;
    const float dt = 1.f / fps;
    std::vector<float> vel(n, 0.f);
    for (int i = 1; i < n; i++) vel[i] = angVel(quats[i - 1], quats[i], dt);
    const float velA = std::min(dt / 0.2f, 1.f);
    for (int i = 1; i < n; i++) vel[i] = vel[i - 1] * (1.f - velA) + vel[i] * velA;
    for (int i = n - 2; i >= 0; i--) vel[i] = vel[i + 1] * (1.f - velA) + vel[i] * velA;

    const float tauS = kSmoothMs / 1000.f;
    const float tauF = kFastMs / 1000.f;
    auto alphaAt = [&](float v) {
        float lin = kMaxVelDeg > 0.f ? std::min(v / kMaxVelDeg, 1.f) : 0.f;
        float ratio = std::pow(std::max(0.f, lin), kResponsiveness);
        float tau = tauS * (1.f - ratio) + tauF * ratio;
        return std::min(dt / (tau + dt), 1.f);
    };
    std::vector<Quat> fwd = quats;
    for (int i = 1; i < n; i++) fwd[i] = qSlerp(fwd[i - 1], quats[i], alphaAt(vel[i]));
    std::vector<Quat> bwd = quats;
    for (int i = n - 2; i >= 0; i--) bwd[i] = qSlerp(bwd[i + 1], quats[i], alphaAt(vel[i]));
    std::vector<Quat> sm(n);
    for (int i = 0; i < n; i++) sm[i] = qSlerp(fwd[i], bwd[i], 0.5f);

    if (kMaxCorrDeg > 0.f) {
        const float maxRad = kMaxCorrDeg * (3.14159265f / 180.f);
        for (int i = 0; i < n; i++) {
            float d = std::min(1.f, std::fabs(qDot(quats[i], sm[i])));
            float angle = 2.f * std::acos(d);
            if (angle > maxRad) {
                float soft = maxRad * (1.f + std::log(angle / maxRad));
                float t = std::min(soft / angle, 1.f);
                sm[i] = qSlerp(quats[i], sm[i], t);
            }
        }
    }
    for (auto& q : sm) q = qNorm(q);
    return sm;
}

uint32_t be32(const uint8_t* p) {
    return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3];
}
uint64_t be64(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; i++) v = (v << 8) | p[i];
    return v;
}
float leF32(const uint8_t* p) {
    float f;
    uint8_t b[4] = {p[0], p[1], p[2], p[3]};
    std::memcpy(&f, b, 4);
    return f;
}

struct Field {
    uint32_t num;
    int wire;
    size_t start, end;
    uint64_t varint;
};

bool readVarint(const uint8_t* b, size_t n, size_t& c, uint64_t& v) {
    v = 0;
    int shift = 0;
    while (c < n && shift < 64) {
        uint8_t byte = b[c++];
        v |= (uint64_t)(byte & 0x7f) << shift;
        if ((byte & 0x80) == 0) return true;
        shift += 7;
    }
    return false;
}

bool walkFields(const uint8_t* b, size_t n, std::vector<Field>& out) {
    size_t c = 0;
    out.clear();
    while (c < n) {
        uint64_t tag = 0;
        if (!readVarint(b, n, c, tag)) return false;
        Field f{};
        f.num = (uint32_t)(tag >> 3);
        f.wire = (int)(tag & 7);
        if (f.wire == 0) {
            f.start = c;
            if (!readVarint(b, n, c, f.varint)) return false;
            f.end = c;
        } else if (f.wire == 5) {
            if (c + 4 > n) return false;
            f.start = c;
            f.end = c + 4;
            c += 4;
        } else if (f.wire == 1) {
            if (c + 8 > n) return false;
            f.start = c;
            f.end = c + 8;
            c += 8;
        } else if (f.wire == 2) {
            uint64_t len = 0;
            if (!readVarint(b, n, c, len)) return false;
            if (len > n - c) return false;
            f.start = c;
            f.end = c + (size_t)len;
            c += (size_t)len;
        } else {
            return !out.empty();
        }
        out.push_back(f);
    }
    return true;
}

void extractFloats(const uint8_t* b, size_t n, std::vector<float>& out) {
    out.clear();
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) {
        if (n >= 16 && (n % 4) == 0) {
            for (size_t i = 0; i + 4 <= n; i += 4) out.push_back(leF32(b + i));
        }
        return;
    }
    for (const auto& f : fs) {
        if (f.wire == 5 && f.end >= f.start + 4) out.push_back(leF32(b + f.start));
        else if (f.wire == 0) out.push_back((float)f.varint);
    }
}

Quat quatFromFloats(const std::vector<float>& f) {
    if (f.size() < 4) return qId();
    return qNorm({f[0], f[1], f[2], f[3]});
}

int jniRead(JNIEnv* env, jobject act, jmethodID cacheMid, jmethodID readMid, jbyteArray buf, int64_t off, uint8_t* dst,
            int len) {
    if (!env || !readMid || !buf || len <= 0) return -1;
    int got = 0;
    while (got < len) {
        int chunk = std::min(len - got, kReadCap);
        jint n = -1;
        if (cacheMid) {
            n = env->CallIntMethod(act, cacheMid, (jlong)(off + got), buf, (jint)chunk);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                n = -1;
            }
        }
        if (n != chunk) {
            n = env->CallIntMethod(act, readMid, (jlong)(off + got), buf, (jint)chunk);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return -1;
            }
        }
        if (n <= 0) return got > 0 ? got : (int)n;
        if (n > chunk) n = chunk;
        env->GetByteArrayRegion(buf, 0, n, reinterpret_cast<jbyte*>(dst + got));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return -1;
        }
        got += n;
        if (n < chunk) break;
    }
    return got;
}

struct JniIo {
    JavaVM* vm = nullptr;
    jobject activity = nullptr;
    JNIEnv* env = nullptr;
    bool attached = false;
    jclass cls = nullptr;
    jmethodID lenMid = nullptr;
    jmethodID readMid = nullptr;
    jmethodID cacheMid = nullptr;
    jmethodID paceMid = nullptr;
    jmethodID closeMid = nullptr;
    jmethodID poseLoadMid = nullptr;
    jmethodID poseSaveMid = nullptr;
    jbyteArray buf = nullptr;

    bool attach() {
        if (!vm || !activity) return false;
        if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env != nullptr;
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return false;
        attached = true;
        return true;
    }
    void detach() {
        if (env && buf) {
            env->DeleteGlobalRef(buf);
            buf = nullptr;
        }
        if (env && cls) {
            env->DeleteGlobalRef(cls);
            cls = nullptr;
        }
        if (attached && vm) vm->DetachCurrentThread();
        attached = false;
        env = nullptr;
    }
    bool resolve() {
        if (!attach()) return false;
        jclass local = env->GetObjectClass(activity);
        if (!local) return false;
        cls = (jclass)env->NewGlobalRef(local);
        env->DeleteLocalRef(local);
        lenMid = env->GetMethodID(cls, "stabFileLength", "()J");
        readMid = env->GetMethodID(cls, "stabRead", "(J[BI)I");
        paceMid = env->GetMethodID(cls, "stabIoPace", "()I");
        closeMid = env->GetMethodID(cls, "stabClose", "()V");
        if (env->ExceptionCheck()) env->ExceptionClear();
        cacheMid = env->GetMethodID(cls, "stabReadCached", "(J[BI)I");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            cacheMid = nullptr;
        }
        poseLoadMid = env->GetMethodID(cls, "stabPoseLoad", "()[B");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            poseLoadMid = nullptr;
        }
        poseSaveMid = env->GetMethodID(cls, "stabPoseSave", "([B)V");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            poseSaveMid = nullptr;
        }
        jbyteArray a = env->NewByteArray(kReadCap);
        if (!a) return false;
        buf = (jbyteArray)env->NewGlobalRef(a);
        env->DeleteLocalRef(a);
        if (env->ExceptionCheck()) env->ExceptionClear();
        return lenMid && readMid && paceMid && closeMid && buf;
    }
    int pace() {
        if (!env || !paceMid) return 0;
        jint v = env->CallIntMethod(activity, paceMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 0;
        }
        return (int)v;
    }
    int read(int64_t off, uint8_t* dst, int len) {
        return jniRead(env, activity, cacheMid, readMid, buf, off, dst, len);
    }
};

void callClose(JavaVM* vm, jobject activity) {
    if (!vm || !activity) return;
    JNIEnv* env = nullptr;
    bool att = false;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        att = true;
    }
    jclass cls = env->GetObjectClass(activity);
    if (cls) {
        jmethodID mid = env->GetMethodID(cls, "stabClose", "()V");
        if (mid) env->CallVoidMethod(activity, mid);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
    }
    if (att) vm->DetachCurrentThread();
}

void callPrepare(JavaVM* vm, jobject activity) {
    if (!vm || !activity) return;
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return;
    jclass cls = env->GetObjectClass(activity);
    if (!cls) return;
    jmethodID mid = env->GetMethodID(cls, "stabPrepare", "()V");
    if (mid) env->CallVoidMethod(activity, mid);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(cls);
}

struct MatSlot {
    float m[16]{};
    bool has = false;
};

struct RawSlot {
    Quat q = qId();
    bool has = false;
};

struct StabState {
    JavaVM* vm = nullptr;
    jobject activity = nullptr;
    std::atomic<bool> stop{false};
    std::atomic<bool> openingReady{false};
    std::atomic<bool> anchored{false};
    std::atomic<int64_t> anchorUs{0};
    std::atomic<int64_t> positionUs{0};
    std::atomic<int64_t> durationUs{0};
    std::atomic<int> frameCount{0};
    std::mutex matMu;
    std::vector<MatSlot> mats;
    std::thread thread;

    std::vector<RawSlot> raw;
    std::vector<char> sampleDone;
    int bias = 0;
    int samplesN = 0;
    int loaded = 0;
    bool fullDone = false;
    bool poseSaved = false;
    float basis[9]{};
    float fps = 30.f;
    float readoutS = 0.018301f;
    float lensH = 3840.f;
    int lastCenter = -2;

    int currentFrame() const {
        int n = frameCount.load();
        if (n <= 0) return -1;
        int64_t pos = positionUs.load();
        if (pos < 0) pos = 0;
        int64_t dur = durationUs.load();
        double f = dur > 0 ? (double)pos / (double)dur * n : (double)pos / 1e6 * fps;
        int fi = (int)std::llround(f);
        if (fi < 0) fi = 0;
        if (fi >= n) fi = n - 1;
        return fi;
    }

    int frameForUs(int64_t pos) const {
        int n = (int)raw.size();
        if (n <= 0) n = frameCount.load();
        if (n <= 0) return 0;
        if (pos < 0) pos = 0;
        int64_t dur = durationUs.load();
        double f = dur > 0 ? (double)pos / (double)dur * n : (double)pos / 1e6 * fps;
        int fi = (int)std::llround(f);
        if (fi < 0) fi = 0;
        if (fi >= n) fi = n - 1;
        return fi;
    }

    void publishRange(int lo, const std::vector<Quat>& corr) {
        std::lock_guard<std::mutex> g(matMu);
        for (int i = 0; i < (int)corr.size(); i++) {
            int fi = lo + i;
            if (fi < 0 || fi >= (int)mats.size()) continue;
            float r[9], o[9];
            quatToMatWxyz(corr[i], r);
            applyBasis(r, basis, o);
            toCol4(o, mats[fi].m);
            mats[fi].has = true;
        }
    }

    void recomputeSpan(int lo, int hi) {
        if (lo < 0) lo = 0;
        if (hi >= (int)raw.size()) hi = (int)raw.size() - 1;
        if (hi < lo) return;
        for (int i = lo; i <= hi; i++)
            if (!raw[i].has) return;
        std::vector<Quat> qs;
        qs.reserve(hi - lo + 1);
        for (int i = lo; i <= hi; i++) qs.push_back(raw[i].q);
        hemisphere(qs);
        std::vector<Quat> sm = smoothQuats(qs, fps);
        std::vector<Quat> corr(qs.size());
        for (size_t i = 0; i < qs.size(); i++) corr[i] = qNorm(qMul(qConj(qs[i]), sm[i]));
        publishRange(lo, corr);
    }

    void recomputeAround(int center) {
        if (fullDone || center < 0 || raw.empty()) return;
        int pad = std::max(8, (int)(fps * 4.f));
        if (!raw[center].has) return;
        int lo = center, hi = center;
        while (lo > 0 && center - lo < pad && raw[lo - 1].has) lo--;
        while (hi + 1 < (int)raw.size() && hi - center < pad && raw[hi + 1].has) hi++;
        if (hi - lo < 3 && hi != (int)raw.size() - 1 && lo != 0) return;
        recomputeSpan(lo, hi);
    }

    void recomputeAll() {
        if (raw.empty()) return;
        for (const auto& s : raw)
            if (!s.has) return;
        recomputeSpan(0, (int)raw.size() - 1);
        fullDone = true;
        Log::Write(Log::Level::Info, Fmt("osv stab full smooth frames=%d fps=%.3f", (int)raw.size(), fps));
    }

    bool waitIo(JniIo& io) {
        while (!stop.load()) {
            int p = io.pace();
            if (p <= 0) return true;
            if (p == 1) {
                std::this_thread::sleep_for(std::chrono::milliseconds(15));
                return true;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(40));
        }
        return false;
    }

    bool readExact(JniIo& io, int64_t off, uint8_t* dst, int n, bool paced) {
        int got = 0;
        while (got < n) {
            if (stop.load()) return false;
            if (paced && !waitIo(io)) return false;
            int r = io.read(off + got, dst + got, n - got);
            if (r <= 0) return false;
            got += r;
        }
        return true;
    }

    bool readBox(JniIo& io, int64_t pos, int64_t fileSize, int64_t& size, char tag[4], int& header, bool paced) {
        uint8_t hdr[16];
        if (pos < 0 || pos + 8 > fileSize) return false;
        if (!readExact(io, pos, hdr, 8, paced)) return false;
        std::memcpy(tag, hdr + 4, 4);
        uint32_t sz = be32(hdr);
        header = 8;
        if (sz == 1) {
            if (!readExact(io, pos + 8, hdr, 8, paced)) return false;
            size = (int64_t)be64(hdr);
            header = 16;
        } else if (sz == 0) {
            size = fileSize - pos;
        } else {
            size = sz;
        }
        return size >= header && pos + size <= fileSize;
    }
};

std::mutex gLife;
std::shared_ptr<StabState> gState;

bool findAtom(const uint8_t* b, size_t begin, size_t end, const char* tag, size_t& pos, size_t& sz) {
    size_t p = begin;
    while (p + 8 <= end) {
        uint32_t s32 = be32(b + p);
        size_t size = s32;
        int header = 8;
        if (s32 == 1) {
            if (p + 16 > end) return false;
            size = (size_t)be64(b + p + 8);
            header = 16;
        } else if (s32 == 0) {
            size = end - p;
        }
        if (size < (size_t)header || p + size > end) return false;
        if (std::memcmp(b + p + 4, tag, 4) == 0) {
            pos = p;
            sz = size;
            return true;
        }
        p += size;
    }
    return false;
}

float parseExposureMs(const uint8_t* b, size_t n) {
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) return NAN;
    std::vector<uint64_t> vals;
    for (const auto& f : fs) {
        if (f.num != 1) continue;
        if (f.wire == 0) vals.push_back(f.varint);
        else if (f.wire == 2) {
            size_t c = f.start;
            while (c < f.end) {
                uint64_t v = 0;
                if (!readVarint(b, f.end, c, v)) break;
                vals.push_back(v);
            }
        }
    }
    if (vals.size() < 2 || vals[0] == 0 || vals[1] == 0) return NAN;
    double ms = (double)vals[0] / (double)vals[1] * 1000.0;
    if (!(ms > 0.0 && ms < 1000.0)) return NAN;
    return (float)ms;
}

Quat sampleHighRate(std::vector<Quat> hr, float t, float frameDur) {
    if (hr.empty()) return qId();
    hemisphere(hr);
    int n = (int)hr.size();
    if (n == 1 || frameDur <= 1e-6f) return hr[n / 2];
    float dt = frameDur / (float)n;
    float x = t / dt;
    if (x < 0.f) x = 0.f;
    if (x > (float)(n - 1)) x = (float)(n - 1);
    int i = (int)x;
    if (i >= n - 1) return hr[n - 1];
    return qSlerp(hr[i], hr[i + 1], x - (float)i);
}

struct SampleParse {
    std::vector<Quat> quats;
    bool hasMount = false;
    float mount[4]{};
    float height = 0.f;
    float lineNs = 0.f;
};

void considerLens(const uint8_t* b, size_t n, SampleParse& out, bool lensA) {
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) return;
    for (const auto& f : fs) {
        if (!lensA) continue;
        if (f.num == 21 && f.wire == 2 && f.end >= f.start + 16) {
            float x = leF32(b + f.start);
            float y = leF32(b + f.start + 4);
            float z = leF32(b + f.start + 8);
            float w = leF32(b + f.start + 12);
            float mag = std::sqrt(x * x + y * y + z * z + w * w);
            if (mag > 0.5f) {
                out.hasMount = true;
                out.mount[0] = x;
                out.mount[1] = y;
                out.mount[2] = z;
                out.mount[3] = w;
            }
        } else if (f.num == 11 && f.wire == 5 && f.end >= f.start + 4) {
            float h = leF32(b + f.start);
            if (h > 100.f && h < 20000.f) out.height = h;
        } else if (f.num == 11 && f.wire == 0) {
            float h = (float)f.varint;
            if (h > 100.f && h < 20000.f) out.height = h;
        }
    }
}

void parseCalibContainer(const uint8_t* b, size_t n, SampleParse& out) {
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) return;
    for (const auto& f : fs) {
        if (f.wire != 2) continue;
        if (f.num == 1) considerLens(b + f.start, f.end - f.start, out, true);
    }
}

void parseVideoMeta(const uint8_t* b, size_t n, SampleParse& out) {
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) return;
    for (const auto& f : fs) {
        if (f.wire == 2 && (f.num == 5 || f.num == 6)) parseCalibContainer(b + f.start, f.end - f.start, out);
    }
}

void parseHeader(const uint8_t* b, size_t n, SampleParse& out) {
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) return;
    for (const auto& f : fs) {
        if (f.wire != 2 || (f.num != 13 && f.num != 11)) continue;
        std::vector<Field> sub;
        if (!walkFields(b + f.start, f.end - f.start, sub)) continue;
        for (const auto& s : sub) {
            if (s.num == 1 && s.wire == 0) {
                float ns = (float)s.varint;
                if (ns >= 1000.f && ns <= 20000.f && (f.num == 13 || out.lineNs <= 0.f)) out.lineNs = ns;
            }
        }
    }
}

Quat parseFrameBlock(const uint8_t* b, size_t n, float readoutS, float frameDur) {
    std::vector<Field> fs;
    if (!walkFields(b, n, fs)) return qId();
    Quat frameQ = qId();
    bool haveFrame = false;
    std::vector<Quat> hr;
    float exposure = NAN;
    int64_t videoTs = -1, blockTs = -1;
    for (const auto& f : fs) {
        if (f.wire != 2) continue;
        const uint8_t* p = b + f.start;
        size_t pn = f.end - f.start;
        if (f.num == 1) {
            std::vector<Field> sub;
            if (!walkFields(p, pn, sub)) continue;
            for (const auto& s : sub)
                if (s.num == 2 && s.wire == 0) videoTs = (int64_t)s.varint;
        } else if (f.num == 2) {
            std::vector<Field> sub;
            if (!walkFields(p, pn, sub)) continue;
            for (const auto& s : sub) {
                if (s.wire != 2) continue;
                const uint8_t* sp = p + s.start;
                size_t sn = s.end - s.start;
                if (s.num == 4) {
                    float e = parseExposureMs(sp, sn);
                    if (e == e) exposure = e;
                } else if (s.num == 9 || s.num == 22) {
                    std::vector<float> fl;
                    extractFloats(sp, sn, fl);
                    if (fl.size() >= 4) {
                        frameQ = quatFromFloats(fl);
                        haveFrame = true;
                    }
                }
            }
        } else if (f.num == 3) {
            std::vector<Field> imu;
            if (!walkFields(p, pn, imu)) continue;
            for (const auto& im : imu) {
                if (im.num != 2 || im.wire != 2) continue;
                std::vector<Field> arr;
                if (!walkFields(p + im.start, im.end - im.start, arr)) continue;
                for (const auto& a : arr) {
                    if (a.num != 1 || a.wire != 2) continue;
                    std::vector<Field> lens;
                    const uint8_t* lp = p + im.start + a.start;
                    size_t ln = a.end - a.start;
                    if (!walkFields(lp, ln, lens)) continue;
                    for (const auto& lf : lens) {
                        if (lf.num == 1 && lf.wire == 0) blockTs = (int64_t)lf.varint;
                        if (lf.num == 3 && lf.wire == 2) {
                            std::vector<float> fl;
                            extractFloats(lp + lf.start, lf.end - lf.start, fl);
                            if (fl.size() >= 4) hr.push_back(quatFromFloats(fl));
                        }
                    }
                }
            }
        }
    }
    float phase = 0.f;
    if (exposure == exposure) {
        float gap = 0.f;
        if (videoTs >= 0 && blockTs >= 0) {
            int32_t d = (int32_t)((uint32_t)videoTs - (uint32_t)blockTs);
            gap = (float)d / 1000.f;
            if (std::fabs(gap) >= 5.f) gap = 0.f;
        }
        phase = (gap - 0.5f * exposure) / 1000.f;
        phase = std::min(0.005f, std::max(-0.040f, phase));
    }
    float t = 0.5f * readoutS + phase;
    if (!hr.empty()) return sampleHighRate(std::move(hr), t, frameDur);
    return haveFrame ? frameQ : qId();
}

void parseSample(const uint8_t* b, size_t n, float readoutS, float frameDur, SampleParse& out) {
    std::vector<Field> top;
    if (!walkFields(b, n, top)) return;
    for (const auto& f : top) {
        if (f.wire != 2) continue;
        const uint8_t* p = b + f.start;
        size_t pn = f.end - f.start;
        if (f.num == 1) parseHeader(p, pn, out);
        else if (f.num == 2) parseVideoMeta(p, pn, out);
        else if (f.num == 3) out.quats.push_back(parseFrameBlock(p, pn, readoutS, frameDur));
    }
}

struct SampleLoc {
    int64_t off;
    int32_t size;
};

bool buildSamples(const std::vector<uint8_t>& moov, std::vector<SampleLoc>& out) {
    size_t moovPos = 0, moovSz = 0;
    if (!findAtom(moov.data(), 0, moov.size(), "moov", moovPos, moovSz)) {
        moovPos = 0;
        moovSz = moov.size();
    }
    int moovHeader = 8;
    if (moovSz >= 4 && be32(moov.data() + moovPos) == 1) moovHeader = 16;
    size_t child = moovPos + moovHeader;
    size_t end = moovPos + moovSz;
    struct Cand {
        size_t stbl, stblSz;
        uint64_t bytes;
    };
    std::vector<Cand> cands;
    size_t p = child;
    while (p + 8 <= end) {
        size_t trakPos, trakSz;
        if (!findAtom(moov.data(), p, end, "trak", trakPos, trakSz)) break;
        p = trakPos + trakSz;
        size_t mdia, minf, stbl, stsd;
        size_t mdiaSz, minfSz, stblSz, stsdSz;
        int th = be32(moov.data() + trakPos) == 1 ? 16 : 8;
        if (!findAtom(moov.data(), trakPos + th, trakPos + trakSz, "mdia", mdia, mdiaSz)) continue;
        int mh = be32(moov.data() + mdia) == 1 ? 16 : 8;
        if (!findAtom(moov.data(), mdia + mh, mdia + mdiaSz, "minf", minf, minfSz)) continue;
        int nh = be32(moov.data() + minf) == 1 ? 16 : 8;
        if (!findAtom(moov.data(), minf + nh, minf + minfSz, "stbl", stbl, stblSz)) continue;
        int sh = be32(moov.data() + stbl) == 1 ? 16 : 8;
        if (!findAtom(moov.data(), stbl + sh, stbl + stblSz, "stsd", stsd, stsdSz)) continue;
        if (stsd + 24 > moov.size()) continue;
        if (std::memcmp(moov.data() + stsd + 20, "djmd", 4) != 0) continue;
        cands.push_back({stbl, stblSz, 0});
    }
    if (cands.empty()) return false;

    auto loadOne = [&](Cand c, std::vector<SampleLoc>& dest) -> bool {
        const uint8_t* b = moov.data();
        int sh = be32(b + c.stbl) == 1 ? 16 : 8;
        size_t stsz, stszSz;
        if (!findAtom(b, c.stbl + sh, c.stbl + c.stblSz, "stsz", stsz, stszSz)) return false;
        if (stsz + 20 > moov.size()) return false;
        uint32_t constSize = be32(b + stsz + 12);
        uint32_t count = be32(b + stsz + 16);
        if (count == 0 || count > 2000000) return false;
        std::vector<uint32_t> sizes(count);
        if (constSize) {
            std::fill(sizes.begin(), sizes.end(), constSize);
        } else {
            if (stsz + 20 + (size_t)count * 4 > moov.size()) return false;
            for (uint32_t i = 0; i < count; i++) sizes[i] = be32(b + stsz + 20 + i * 4);
        }
        std::vector<int64_t> chunks;
        size_t stco, stcoSz;
        if (findAtom(b, c.stbl + sh, c.stbl + c.stblSz, "stco", stco, stcoSz)) {
            uint32_t n = be32(b + stco + 12);
            if (stco + 16 + (size_t)n * 4 > moov.size()) return false;
            chunks.resize(n);
            for (uint32_t i = 0; i < n; i++) chunks[i] = be32(b + stco + 16 + i * 4);
        } else if (findAtom(b, c.stbl + sh, c.stbl + c.stblSz, "co64", stco, stcoSz)) {
            uint32_t n = be32(b + stco + 12);
            if (stco + 16 + (size_t)n * 8 > moov.size()) return false;
            chunks.resize(n);
            for (uint32_t i = 0; i < n; i++) chunks[i] = (int64_t)be64(b + stco + 16 + i * 8);
        } else {
            return false;
        }
        size_t stsc, stscSz;
        if (!findAtom(b, c.stbl + sh, c.stbl + c.stblSz, "stsc", stsc, stscSz)) return false;
        uint32_t runsN = be32(b + stsc + 12);
        if (stsc + 16 + (size_t)runsN * 12 > moov.size()) return false;
        std::vector<std::pair<uint32_t, uint32_t>> runs;
        runs.reserve(runsN);
        for (uint32_t i = 0; i < runsN; i++) {
            uint32_t first = be32(b + stsc + 16 + i * 12);
            uint32_t spc = be32(b + stsc + 16 + i * 12 + 4);
            runs.push_back({first, spc});
        }
        dest.clear();
        dest.reserve(count);
        size_t cursor = 0;
        for (size_t ci = 0; ci < chunks.size() && cursor < sizes.size(); ci++) {
            uint32_t chunk1 = (uint32_t)ci + 1;
            uint32_t spc = 0;
            for (auto& r : runs) {
                if (r.first <= chunk1) spc = r.second;
                else break;
            }
            int64_t off = chunks[ci];
            for (uint32_t k = 0; k < spc && cursor < sizes.size(); k++) {
                SampleLoc s;
                s.off = off;
                s.size = (int32_t)sizes[cursor];
                dest.push_back(s);
                off += sizes[cursor];
                cursor++;
            }
        }
        return !dest.empty();
    };

    std::vector<SampleLoc> best;
    uint64_t bestBytes = 0;
    for (auto& c : cands) {
        std::vector<SampleLoc> one;
        if (!loadOne(c, one)) continue;
        uint64_t bytes = 0;
        for (auto& s : one) bytes += (uint32_t)std::max(0, s.size);
        if (bytes > bestBytes) {
            bestBytes = bytes;
            best.swap(one);
        }
    }
    if (best.empty()) return false;
    out.swap(best);
    return true;
}

struct BurstJob {
    int si = -1;
    int64_t off = 0;
    int size = 0;
    std::vector<uint8_t> bytes;
    bool ok = false;
};

void parallelRead(JavaVM* vm, jobject activity, jmethodID cacheMid, jmethodID readMid, std::vector<BurstJob>& jobs,
                  const std::atomic<bool>& stop) {
    if (jobs.empty() || !vm || !activity || !readMid) return;
    int workers = std::min(kBurstWorkers, (int)jobs.size());
    std::atomic<int> next{0};
    std::vector<std::thread> threads;
    threads.reserve((size_t)workers);
    for (int t = 0; t < workers; t++) {
        threads.emplace_back([&]() {
            JNIEnv* env = nullptr;
            bool att = false;
            if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
                if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
                att = true;
            }
            jbyteArray buf = env->NewByteArray(kReadCap);
            if (!buf) {
                if (att) vm->DetachCurrentThread();
                return;
            }
            while (!stop.load()) {
                int i = next.fetch_add(1);
                if (i >= (int)jobs.size()) break;
                BurstJob& job = jobs[i];
                if (job.size <= 0 || job.size > 4 * 1024 * 1024) continue;
                job.bytes.assign((size_t)job.size, 0);
                int got = 0;
                bool ok = true;
                while (got < job.size) {
                    if (stop.load()) {
                        ok = false;
                        break;
                    }
                    int r = jniRead(env, activity, cacheMid, readMid, buf, job.off + got, job.bytes.data() + got,
                                    job.size - got);
                    if (r <= 0) {
                        ok = false;
                        break;
                    }
                    got += r;
                }
                job.ok = ok && got == job.size;
            }
            env->DeleteLocalRef(buf);
            if (att) vm->DetachCurrentThread();
        });
    }
    for (auto& th : threads) {
        if (th.joinable()) th.join();
    }
}

bool loadPose(JniIo& io, StabState& st) {
    if (!io.env || !io.poseLoadMid) return false;
    jbyteArray arr = (jbyteArray)io.env->CallObjectMethod(io.activity, io.poseLoadMid);
    if (io.env->ExceptionCheck()) {
        io.env->ExceptionClear();
        return false;
    }
    if (!arr) return false;
    jsize nbytes = io.env->GetArrayLength(arr);
    std::vector<uint8_t> b;
    if (nbytes > 0) {
        b.resize((size_t)nbytes);
        io.env->GetByteArrayRegion(arr, 0, nbytes, reinterpret_cast<jbyte*>(b.data()));
    }
    io.env->DeleteLocalRef(arr);
    if (io.env->ExceptionCheck()) {
        io.env->ExceptionClear();
        return false;
    }
    if (b.size() < 52 || std::memcmp(b.data(), "OSV2", 4) != 0) return false;
    uint32_t frames = 0;
    std::memcpy(&frames, b.data() + 4, 4);
    if (frames < 1 || frames > 500000) return false;
    if (b.size() != 52u + (size_t)frames * 16u) return false;
    float fps = 0.f, readout = 0.f, basis[9]{};
    std::memcpy(&fps, b.data() + 8, 4);
    std::memcpy(&readout, b.data() + 12, 4);
    std::memcpy(basis, b.data() + 16, sizeof(basis));
    if (basis[0] != basis[0]) return false;
    float q0 = 0.f;
    std::memcpy(&q0, b.data() + 52, 4);
    if (q0 != q0) return false;
    int64_t dur = st.durationUs.load();
    if (dur > 0) {
        float expect = (float)frames * 1e6f / (float)dur;
        if (expect < 1.f || expect > 240.f) return false;
        fps = std::min(240.f, std::max(1.f, expect));
    } else if (!(fps >= 1.f && fps <= 240.f)) {
        return false;
    }
    st.fps = fps;
    if (readout >= 0.008f && readout <= 0.040f) st.readoutS = readout;
    std::memcpy(st.basis, basis, sizeof(basis));
    st.raw.assign(frames, {});
    const uint8_t* qp = b.data() + 52;
    for (uint32_t i = 0; i < frames; i++) {
        std::memcpy(&st.raw[i].q, qp + (size_t)i * 16u, 16);
        st.raw[i].has = true;
    }
    {
        std::lock_guard<std::mutex> g(st.matMu);
        st.mats.assign(frames, {});
        st.frameCount.store((int)frames);
    }
    st.loaded = (int)frames;
    st.recomputeAll();
    return st.fullDone;
}

void savePose(JniIo& io, StabState& st) {
    if (st.poseSaved || !io.env || !io.poseSaveMid || !st.fullDone || st.raw.empty()) return;
    for (const auto& s : st.raw)
        if (!s.has) return;
    const int n = (int)st.raw.size();
    std::vector<uint8_t> b(52u + (size_t)n * 16u);
    std::memcpy(b.data(), "OSV2", 4);
    uint32_t frames = (uint32_t)n;
    std::memcpy(b.data() + 4, &frames, 4);
    std::memcpy(b.data() + 8, &st.fps, 4);
    std::memcpy(b.data() + 12, &st.readoutS, 4);
    std::memcpy(b.data() + 16, st.basis, sizeof(st.basis));
    for (int i = 0; i < n; i++) std::memcpy(b.data() + 52 + (size_t)i * 16u, &st.raw[i].q, 16);
    jbyteArray arr = io.env->NewByteArray((jsize)b.size());
    if (!arr) return;
    io.env->SetByteArrayRegion(arr, 0, (jsize)b.size(), reinterpret_cast<const jbyte*>(b.data()));
    io.env->CallVoidMethod(io.activity, io.poseSaveMid, arr);
    if (io.env->ExceptionCheck()) io.env->ExceptionClear();
    io.env->DeleteLocalRef(arr);
    st.poseSaved = true;
    Log::Write(Log::Level::Info, Fmt("osv stab pose cached frames=%d", n));
}

float infoFloat(const std::string& info, const char* key, float def) {
    std::string token = std::string(key) + "=";
    auto p = info.find(token);
    if (p == std::string::npos) return def;
    const char* s = info.c_str() + p + token.size();
    char* end = nullptr;
    float v = std::strtof(s, &end);
    return end == s ? def : v;
}

std::string kvName(const uint8_t* p) {
    size_t n = 0;
    while (n < 32 && p[n]) n++;
    return std::string(reinterpret_cast<const char*>(p), n);
}

struct KdImu {
    double t = 0;
    float gyr[3]{};
    float acc[3]{};
};

struct DQuat {
    double w = 1, x = 0, y = 0, z = 0;
};

DQuat dqMul(DQuat a, DQuat b) {
    return {a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z, a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x, a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w};
}

DQuat dqNorm(DQuat a) {
    double n = std::sqrt(a.w * a.w + a.x * a.x + a.y * a.y + a.z * a.z);
    if (n < 1e-300) return {};
    return {a.w / n, a.x / n, a.y / n, a.z / n};
}

DQuat dqFromRotvec(double x, double y, double z) {
    double a = std::sqrt(x * x + y * y + z * z);
    if (a < 1e-15) return {};
    double s = std::sin(a * 0.5) / a;
    return {std::cos(a * 0.5), x * s, y * s, z * s};
}

void dqRotate(DQuat q, double x, double y, double z, double& ox, double& oy, double& oz) {
    DQuat p{0, x, y, z};
    DQuat c{q.w, -q.x, -q.y, -q.z};
    DQuat r = dqMul(dqMul(q, p), c);
    ox = r.x;
    oy = r.y;
    oz = r.z;
}

DQuat tiltTowardUp(double x, double y, double z, double gain) {
    double n = std::sqrt(x * x + y * y + z * z);
    if (n < 1e-9) return {};
    double fx = x / n, fy = y / n, fz = z / n;
    double ax = fy, ay = -fx;
    double s = std::sqrt(ax * ax + ay * ay);
    if (s < 1e-12) return {};
    double ang = std::acos(std::min(1.0, std::max(-1.0, fz))) * gain;
    return dqFromRotvec(ax / s * ang, ay / s * ang, 0);
}

struct KvPick {
    bool* hdr = nullptr;
    std::string* info = nullptr;
    std::vector<uint64_t>* pts = nullptr;
    std::vector<uint8_t>* imu = nullptr;
    std::vector<uint8_t>* exp = nullptr;
};

void kvScan(const std::vector<uint8_t>& box, KvPick pick) {
    if (box.size() < 4) return;
    uint32_t n = 0;
    std::memcpy(&n, box.data(), 4);
    size_t off = 4;
    for (uint32_t i = 0; i < n; i++) {
        if (off + 44 > box.size()) return;
        std::string name = kvName(box.data() + off);
        std::string ty = kvName(box.data() + off + 32);
        uint32_t count = 0;
        std::memcpy(&count, box.data() + off + 40, 4);
        off += 44;
        int es = 1;
        if (ty == "U16" || ty == "S16") es = 2;
        else if (ty == "U32" || ty == "S32" || ty == "FLOAT") es = 4;
        else if (ty == "U64" || ty == "S64" || ty == "DOUBLE") es = 8;
        size_t len = (size_t)count * (size_t)es;
        if (off + len > box.size()) return;
        const uint8_t* data = box.data() + off;
        if (pick.hdr && name == "HDR" && ty == "U8" && len >= 1) *pick.hdr = data[0] != 0;
        if (pick.info && name == "INFO") {
            size_t z = 0;
            while (z < len && data[z]) z++;
            pick.info->assign(reinterpret_cast<const char*>(data), z);
        }
        if (pick.pts && name == "PTS" && len >= 8) {
            pick.pts->resize(len / 8);
            std::memcpy(pick.pts->data(), data, pick.pts->size() * 8);
        }
        if (pick.imu && name == "IMU") pick.imu->assign(data, data + len);
        if (pick.exp && name == "EXP") pick.exp->assign(data, data + len);
        off += len;
    }
}

Quat quatAtTime(const std::vector<double>& ts, const std::vector<Quat>& qs, double t) {
    int n = (int)ts.size();
    if (n <= 0) return qId();
    if (t <= ts[0]) return qs[0];
    if (t >= ts[n - 1]) return qs[n - 1];
    int lo = 0, hi = n - 1;
    while (lo + 1 < hi) {
        int mid = (lo + hi) / 2;
        if (ts[mid] <= t) lo = mid;
        else hi = mid;
    }
    double span = ts[hi] - ts[lo];
    float f = span > 0 ? (float)((t - ts[lo]) / span) : 0.f;
    if (f < 0.f) f = 0.f;
    if (f > 1.f) f = 1.f;
    return qSlerp(qs[lo], qs[hi], f);
}

bool loadKandao(StabState& st, JniIo& io, int64_t kfixAt, int64_t kfixLen, int64_t kvarAt, int64_t kvarLen) {
    if (kfixLen < 4 || kvarLen < 4 || kfixLen > 4 * 1024 * 1024 || kvarLen > 128 * 1024 * 1024) return false;
    std::vector<uint8_t> kfix((size_t)kfixLen), kvar((size_t)kvarLen);
    if (!st.readExact(io, kfixAt, kfix.data(), (int)kfix.size(), false)) return false;
    if (!st.readExact(io, kvarAt, kvar.data(), (int)kvar.size(), false)) return false;

    bool hdr = false;
    std::string info;
    std::vector<uint64_t> pts;
    std::vector<uint8_t> imuBytes, expBytes;
    KvPick fixPick;
    fixPick.hdr = &hdr;
    kvScan(kfix, fixPick);
    KvPick varPick;
    varPick.info = &info;
    varPick.pts = &pts;
    varPick.imu = &imuBytes;
    varPick.exp = &expBytes;
    kvScan(kvar, varPick);

    float gRange = infoFloat(info, "V_G_RANGE", 2000.f);
    float aRange = infoFloat(info, "V_A_RANGE", 16.f);
    if (!(gRange > 1.f && gRange < 20000.f)) gRange = 2000.f;
    if (!(aRange > 0.1f && aRange < 128.f)) aRange = 16.f;
    const float gs = gRange / 32768.f;
    const float as_ = aRange / 32768.f;
    std::vector<KdImu> imu;
    imu.reserve(imuBytes.size() / 20);
    for (size_t i = 0; i + 20 <= imuBytes.size(); i += 20) {
        const uint8_t* c = imuBytes.data() + i;
        uint64_t tus = 0;
        std::memcpy(&tus, c, 8);
        auto i16at = [&](int o) -> float {
            int16_t v = 0;
            std::memcpy(&v, c + o, 2);
            return (float)v;
        };
        KdImu s;
        s.t = (double)tus * 1e-6;
        s.gyr[0] = i16at(8) * gs;
        s.gyr[1] = i16at(10) * gs;
        s.gyr[2] = i16at(12) * gs;
        s.acc[0] = i16at(14) * as_;
        s.acc[1] = i16at(16) * as_;
        s.acc[2] = i16at(18) * as_;
        imu.push_back(s);
    }
    std::vector<float> shutter;
    shutter.reserve(expBytes.size() / 8);
    for (size_t i = 0; i + 8 <= expBytes.size(); i += 8) {
        uint32_t us = 0;
        std::memcpy(&us, expBytes.data() + i + 4, 4);
        shutter.push_back((float)us * 1e-6f);
    }
    if (imu.size() < 16 || pts.empty()) {
        Log::Write(Log::Level::Info, Fmt("kandao stab: no motion imu=%d pts=%d", (int)imu.size(), (int)pts.size()));
        return false;
    }

    const double deg = 3.14159265358979323846 / 180.0;
    double bsum[3] = {};
    int nb = 0;
    for (const auto& s : imu) {
        double wm = std::sqrt((double)s.gyr[0] * s.gyr[0] + (double)s.gyr[1] * s.gyr[1] + (double)s.gyr[2] * s.gyr[2]);
        double am = std::sqrt((double)s.acc[0] * s.acc[0] + (double)s.acc[1] * s.acc[1] + (double)s.acc[2] * s.acc[2]);
        if (wm < 3.0 && am > 0.85 && am < 1.15) {
            bsum[0] += s.gyr[0] * deg;
            bsum[1] += s.gyr[1] * deg;
            bsum[2] += s.gyr[2] * deg;
            nb++;
        }
    }
    double bias[3] = {};
    if (nb >= 200) {
        bias[0] = bsum[0] / nb;
        bias[1] = bsum[1] / nb;
        bias[2] = bsum[2] / nb;
    }

    const int nImu = (int)imu.size();
    std::vector<double> ts(nImu);
    for (int k = 0; k < nImu; k++) ts[k] = imu[k].t;
    auto stepAt = [&](int k) -> DQuat {
        double dt = ts[k + 1] - ts[k];
        if (dt < 0) dt = 0;
        if (dt > 0.05) dt = 0.05;
        double w0[3], w1[3];
        for (int a = 0; a < 3; a++) {
            w0[a] = imu[k].gyr[a] * deg - bias[a];
            w1[a] = imu[k + 1].gyr[a] * deg - bias[a];
        }
        return dqFromRotvec((w0[0] + w1[0]) * 0.5 * dt, (w0[1] + w1[1]) * 0.5 * dt, (w0[2] + w1[2]) * 0.5 * dt);
    };
    DQuat q{};
    double gsum[3] = {};
    for (int k = 0; k < nImu; k++) {
        double ox, oy, oz;
        dqRotate(q, imu[k].acc[0], imu[k].acc[1], imu[k].acc[2], ox, oy, oz);
        gsum[0] += ox;
        gsum[1] += oy;
        gsum[2] += oz;
        if (k + 1 < nImu) q = dqNorm(dqMul(q, stepAt(k)));
    }
    q = tiltTowardUp(gsum[0], gsum[1], gsum[2], 1.0);
    const double tau = 100.0;
    const double lpTau = 2.0;
    std::vector<Quat> stream(nImu);
    double lp[3] = {0, 0, 1};
    for (int k = 0; k < nImu; k++) {
        stream[k] = qNorm(Quat{(float)q.w, (float)q.x, (float)q.y, (float)q.z});
        if (k + 1 >= nImu) break;
        double dt = ts[k + 1] - ts[k];
        if (dt < 0) dt = 0;
        if (dt > 0.05) dt = 0.05;
        q = dqNorm(dqMul(q, stepAt(k)));
        double ox, oy, oz;
        dqRotate(q, imu[k + 1].acc[0], imu[k + 1].acc[1], imu[k + 1].acc[2], ox, oy, oz);
        double kf = dt / lpTau;
        if (kf > 1) kf = 1;
        lp[0] += (ox - lp[0]) * kf;
        lp[1] += (oy - lp[1]) * kf;
        lp[2] += (oz - lp[2]) * kf;
        double g = dt / tau;
        if (g > 1) g = 1;
        q = dqNorm(dqMul(tiltTowardUp(lp[0], lp[1], lp[2], g), q));
    }

    int nFrames = (int)pts.size();
    if (nFrames < 1) return false;
    if (nFrames > 500000) nFrames = 500000;
    int64_t dur = st.durationUs.load();
    float fps = 30.f;
    if (dur > 0) fps = std::min(240.f, std::max(1.f, (float)nFrames * 1e6f / (float)dur));
    else {
        float vf = infoFloat(info, "V_FPS", 30.f);
        if (vf >= 1.f && vf <= 240.f) fps = vf;
    }
    st.fps = fps;
    st.readoutS = hdr ? 0.0246f : 0.0194f;
    const double readout = (double)st.readoutS;
    const double latency = hdr ? 0.008 : 0.0046;
    const double frameDur = 1.0 / (double)fps;
    const int last = (int)pts.size() - 1;
    st.raw.assign(nFrames, {});
    {
        std::lock_guard<std::mutex> g(st.matMu);
        st.mats.assign(nFrames, {});
        st.frameCount.store(nFrames);
    }
    std::memset(st.basis, 0, sizeof(st.basis));
    st.basis[0] = st.basis[4] = st.basis[8] = 1.f;
    for (int i = 0; i < nFrames; i++) {
        int pi = i < (int)pts.size() ? i : last;
        double shutterS = 0;
        if (!shutter.empty()) shutterS = shutter[pi < (int)shutter.size() ? pi : (int)shutter.size() - 1];
        double tc = (double)pts[pi] * 1e-6 + readout * 0.5 - shutterS * 0.5 + latency;
        if (i >= (int)pts.size()) tc += (i - last) * frameDur;
        st.raw[i].q = quatAtTime(ts, stream, tc);
        st.raw[i].has = true;
    }
    st.loaded = nFrames;
    st.recomputeAll();
    Log::Write(Log::Level::Info,
               Fmt("kandao stab frames=%d imu=%d hdr=%d restBias=%d fps=%.2f", nFrames, nImu, hdr ? 1 : 0, nb, fps));
    return st.fullDone;
}

void runStab(const std::shared_ptr<StabState>& st) {
    struct OpenGuard {
        StabState* s;
        ~OpenGuard() {
            if (s) s->openingReady.store(true);
        }
    } guard{st.get()};

    JniIo io;
    io.vm = st->vm;
    io.activity = st->activity;
    if (!io.resolve()) {
        Log::Write(Log::Level::Error, "osv stab: jni resolve failed");
        io.detach();
        return;
    }
    basisFromLens(kLensA, st->basis);
    if (loadPose(io, *st)) {
        st->openingReady.store(true);
        Log::Write(Log::Level::Info, Fmt("osv stab pose cache hit frames=%d", st->frameCount.load()));
        while (!st->stop.load()) std::this_thread::sleep_for(std::chrono::milliseconds(50));
        io.detach();
        return;
    }
    jlong fileLen = io.env->CallLongMethod(st->activity, io.lenMid);
    if (io.env->ExceptionCheck()) {
        io.env->ExceptionClear();
        fileLen = -1;
    }
    if (fileLen <= 32 || st->stop.load()) {
        Log::Write(Log::Level::Info, "osv stab: no readable file");
        io.detach();
        return;
    }
    int64_t fileSize = (int64_t)fileLen;
    int64_t pos = 0;
    int64_t moovAt = -1, moovSize = 0;
    int64_t kfixAt = -1, kfixLen = 0, kvarAt = -1, kvarLen = 0;
    while (pos + 8 <= fileSize && !st->stop.load()) {
        int64_t sz = 0;
        char tag[4];
        int header = 8;
        int64_t prev = pos;
        if (!st->readBox(io, pos, fileSize, sz, tag, header, false)) break;
        if (std::memcmp(tag, "moov", 4) == 0) {
            moovAt = pos;
            moovSize = sz;
        } else if (std::memcmp(tag, "kfix", 4) == 0) {
            kfixAt = pos + header;
            kfixLen = sz - header;
        } else if (std::memcmp(tag, "kvar", 4) == 0) {
            kvarAt = pos + header;
            kvarLen = sz - header;
        }
        pos += sz;
        if (pos <= prev) break;
    }
    if (kfixAt >= 0 && kvarAt >= 0) {
        if (loadKandao(*st, io, kfixAt, kfixLen, kvarAt, kvarLen)) {
            savePose(io, *st);
            st->openingReady.store(true);
            while (!st->stop.load()) std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
        io.detach();
        return;
    }
    if (moovAt < 0 || moovSize <= 8 || moovSize > 64 * 1024 * 1024) {
        Log::Write(Log::Level::Info, "osv stab: moov not found");
        io.detach();
        return;
    }
    std::vector<uint8_t> moov((size_t)moovSize);
    if (!st->readExact(io, moovAt, moov.data(), (int)moov.size(), false)) {
        Log::Write(Log::Level::Info, "osv stab: moov read failed");
        io.detach();
        return;
    }
    std::vector<SampleLoc> locs;
    if (!buildSamples(moov, locs)) {
        Log::Write(Log::Level::Info, "osv stab: no djmd track");
        io.detach();
        return;
    }
    moov.clear();
    moov.shrink_to_fit();
    st->samplesN = (int)locs.size();
    st->sampleDone.assign(locs.size(), 0);
    Log::Write(Log::Level::Info, Fmt("osv stab djmd samples=%d", st->samplesN));

    auto allocFrames = [&](int n) {
        if (n <= 0) return;
        st->raw.assign(n, {});
        {
            std::lock_guard<std::mutex> g(st->matMu);
            st->mats.assign(n, {});
            st->frameCount.store(n);
        }
        int64_t dur = st->durationUs.load();
        if (dur > 0) st->fps = std::min(240.f, std::max(1.f, (float)n * 1e6f / (float)dur));
        if (st->readoutS < 0.001f) st->readoutS = st->fps > 40.f ? 0.016228f : 0.018301f;
    };

    auto readSample = [&](int si, std::vector<uint8_t>& bytes, bool paced) -> bool {
        if (si < 0 || si >= (int)locs.size()) return false;
        int32_t sz = locs[si].size;
        if (sz <= 0 || sz > 4 * 1024 * 1024) return false;
        bytes.resize(sz);
        for (int t = 0; t < 3 && !st->stop.load(); t++) {
            if (paced && !st->waitIo(io)) return false;
            if (st->readExact(io, locs[si].off, bytes.data(), sz, false)) return true;
            std::this_thread::sleep_for(std::chrono::milliseconds(40));
        }
        return false;
    };

    std::vector<uint8_t> bytes;
    SampleParse parsed;
    bool got0 = readSample(0, bytes, false);
    if (got0) {
        float frameDur = 1.f / st->fps;
        parseSample(bytes.data(), bytes.size(), st->readoutS, frameDur, parsed);
        if (parsed.height > 0.f) st->lensH = parsed.height;
        if (parsed.hasMount) basisFromLens(parsed.mount, st->basis);
    }
    bool readoutFromFile = false;
    if (parsed.lineNs > 0.f) {
        float ms = parsed.lineNs * (st->lensH > 0.f ? st->lensH : 3840.f) / 1e6f;
        if (ms >= 8.f && ms <= 40.f) {
            st->readoutS = ms / 1000.f;
            readoutFromFile = true;
        }
    }
    if (!got0) {
        Log::Write(Log::Level::Info, "osv stab: first djmd sample unreadable");
        io.detach();
        return;
    }
    st->sampleDone[0] = 1;
    st->bias = parsed.quats.empty() ? 1 : 0;
    int frames = st->samplesN - st->bias;
    if (frames < 1) frames = st->samplesN;
    allocFrames(frames);
    if (!readoutFromFile) st->readoutS = st->fps > 40.f ? 0.016228f : 0.018301f;
    if (st->bias == 0) {
        parsed.quats.clear();
        parseSample(bytes.data(), bytes.size(), st->readoutS, 1.f / std::max(st->fps, 1.f), parsed);
    }
    if (st->samplesN == 1 && (int)parsed.quats.size() > 1) {
        int n = (int)parsed.quats.size();
        allocFrames(n);
        for (int i = 0; i < n; i++) {
            st->raw[i].q = parsed.quats[i];
            st->raw[i].has = true;
        }
        st->loaded = n;
        st->recomputeAll();
        savePose(io, *st);
        st->openingReady.store(true);
        Log::Write(Log::Level::Info, Fmt("osv stab single-sample frames=%d", n));
        while (!st->stop.load()) std::this_thread::sleep_for(std::chrono::milliseconds(50));
        io.detach();
        return;
    }
    if (!parsed.quats.empty() && st->bias == 0 && !st->raw.empty()) {
        st->raw[0].q = parsed.quats[parsed.quats.size() / 2];
        st->raw[0].has = true;
        st->loaded++;
    }
    Log::Write(Log::Level::Info,
               Fmt("osv stab frames=%d bias=%d fps=%.3f readoutMs=%.2f mount=%d", frames, st->bias, st->fps,
                   st->readoutS * 1000.f, parsed.hasMount ? 1 : 0));

    auto ingest = [&](int si, const uint8_t* data, int n) {
        if (si < 0 || si >= st->samplesN) return;
        st->sampleDone[si] = 1;
        if (!data || n <= 0) return;
        SampleParse sp;
        parseSample(data, (size_t)n, st->readoutS, 1.f / std::max(st->fps, 1.f), sp);
        if (sp.quats.empty()) return;
        int fi = si - st->bias;
        if (fi < 0 || fi >= (int)st->raw.size() || st->raw[fi].has) return;
        st->raw[fi].q = sp.quats[sp.quats.size() / 2];
        st->raw[fi].has = true;
        st->loaded++;
    };

    for (int i = 0; i < 800 && !st->stop.load() && !st->anchored.load(); i++) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    int64_t aUs = st->anchored.load() ? st->anchorUs.load() : st->positionUs.load();
    int ahead = std::max(8, (int)std::lround(st->fps * 4.f));
    if (ahead > 240) ahead = 240;
    int back = std::max(0, (int)std::lround(st->fps * 0.5f));
    int anchor = st->frameForUs(aUs);
    int winLo = std::max(0, anchor - back);
    int winHi = st->raw.empty() ? -1 : std::min((int)st->raw.size() - 1, anchor + ahead);
    std::vector<BurstJob> jobs;
    if (winHi >= winLo) {
        for (int fi = winLo; fi <= winHi; fi++) {
            int si = fi + st->bias;
            if (si < 0 || si >= st->samplesN || st->sampleDone[si]) continue;
            int32_t sz = locs[si].size;
            if (sz <= 0 || sz > 4 * 1024 * 1024) {
                st->sampleDone[si] = 1;
                continue;
            }
            BurstJob job;
            job.si = si;
            job.off = locs[si].off;
            job.size = sz;
            jobs.push_back(std::move(job));
        }
    }
    const auto burstT0 = std::chrono::steady_clock::now();
    parallelRead(st->vm, st->activity, io.cacheMid, io.readMid, jobs, st->stop);
    int got = 0;
    for (auto& job : jobs) {
        if (!job.ok) {
            if (job.si >= 0) st->sampleDone[job.si] = 1;
            continue;
        }
        int before = st->loaded;
        ingest(job.si, job.bytes.data(), job.size);
        if (st->loaded > before) got++;
    }
    if (winHi >= winLo && anchor >= 0 && anchor < (int)st->raw.size()) {
        if (st->raw[anchor].has) {
            int a = anchor, b = anchor;
            while (a > winLo && st->raw[a - 1].has) a--;
            while (b < winHi && st->raw[b + 1].has) b++;
            st->recomputeSpan(a, b);
        } else {
            int runA = -1, bestA = -1, bestB = -1;
            for (int i = winLo; i <= winHi; i++) {
                if (st->raw[i].has) {
                    if (runA < 0) runA = i;
                    if (bestA < 0 || i - runA > bestB - bestA) {
                        bestA = runA;
                        bestB = i;
                    }
                } else {
                    runA = -1;
                }
            }
            if (bestA >= 0) st->recomputeSpan(bestA, bestB);
        }
    }
    st->openingReady.store(true);
    const int burstMs = (int)std::chrono::duration_cast<std::chrono::milliseconds>(
                             std::chrono::steady_clock::now() - burstT0)
                             .count();
    Log::Write(Log::Level::Info, Fmt("osv stab opening frame=%d window=%d..%d got=%d/%d ms=%d anchor=%d", anchor,
                                     winLo, winHi, got, (int)jobs.size(), burstMs, st->anchored.load() ? 1 : 0));

    auto pickNear = [&](int want) {
        std::vector<int> out;
        if (want < 1 || st->samplesN <= 0) return out;
        int center = st->currentFrame();
        int centerSi = center >= 0 ? center + st->bias : st->bias;
        if (centerSi < 0) centerSi = 0;
        if (centerSi >= st->samplesN) centerSi = st->samplesN - 1;
        for (int d = 0; d < st->samplesN && (int)out.size() < want; d++) {
            int a = centerSi - d;
            int b = centerSi + d;
            if (b >= 0 && b < st->samplesN && !st->sampleDone[b]) out.push_back(b);
            if ((int)out.size() >= want) break;
            if (a >= 0 && a < st->samplesN && a != b && !st->sampleDone[a]) out.push_back(a);
        }
        return out;
    };

    while (!st->stop.load()) {
        int center = st->currentFrame();
        if (center >= 0 && center != st->lastCenter) {
            st->lastCenter = center;
            st->recomputeAround(center);
        }
        if (st->loaded >= (int)st->raw.size() && !st->raw.empty()) {
            st->recomputeAll();
            savePose(io, *st);
            while (!st->stop.load()) std::this_thread::sleep_for(std::chrono::milliseconds(50));
            break;
        }
        int pace = io.pace();
        if (pace >= 2) std::this_thread::sleep_for(std::chrono::milliseconds(40));
        else if (pace == 1) std::this_thread::sleep_for(std::chrono::milliseconds(15));
        if (st->stop.load()) break;
        int want = pace <= 0 ? kBurstWorkers : (pace == 1 ? 1 : kBurstWorkers);
        std::vector<int> sis = pickNear(want);
        if (pace >= 2) {
            // Cushion is thin: only the samples the held picture is about to show.
            std::vector<int> kept;
            int pad = std::max(8, (int)std::lround(st->fps * 4.f));
            for (int si : sis) {
                int fi = si - st->bias;
                if (center >= 0 && std::abs(fi - center) <= pad) kept.push_back(si);
            }
            sis.swap(kept);
        }
        if (sis.empty()) {
            if (pace < 2) {
                st->recomputeAll();
                if (st->fullDone) savePose(io, *st);
                std::this_thread::sleep_for(std::chrono::milliseconds(40));
            }
            continue;
        }
        if (sis.size() == 1) {
            bool ok = readSample(sis[0], bytes, false);
            if (!ok) {
                st->sampleDone[sis[0]] = 1;
                continue;
            }
            ingest(sis[0], bytes.data(), (int)bytes.size());
        } else {
            std::vector<BurstJob> batch;
            batch.reserve(sis.size());
            for (int si : sis) {
                int32_t sz = locs[si].size;
                if (sz <= 0 || sz > 4 * 1024 * 1024) {
                    st->sampleDone[si] = 1;
                    continue;
                }
                BurstJob job;
                job.si = si;
                job.off = locs[si].off;
                job.size = sz;
                batch.push_back(std::move(job));
            }
            parallelRead(st->vm, st->activity, io.cacheMid, io.readMid, batch, st->stop);
            for (auto& job : batch) {
                if (!job.ok) {
                    if (job.si >= 0) st->sampleDone[job.si] = 1;
                    continue;
                }
                ingest(job.si, job.bytes.data(), job.size);
            }
        }
        if (center >= 0) st->recomputeAround(center);
    }
    io.detach();
}

}  // namespace

void OsvStabStart(JavaVM* vm, jobject activity, int64_t durationUs) {
    OsvStabStop();
    if (!vm || !activity) return;
    callPrepare(vm, activity);
    auto st = std::make_shared<StabState>();
    st->vm = vm;
    st->activity = activity;
    st->durationUs.store(durationUs > 0 ? durationUs : 0);
    {
        std::lock_guard<std::mutex> g(gLife);
        gState = st;
    }
    st->thread = std::thread([st]() {
        try {
            runStab(st);
        } catch (...) {
            st->openingReady.store(true);
            Log::Write(Log::Level::Error, "osv stab: worker failed");
        }
    });
    Log::Write(Log::Level::Info, Fmt("osv stab start durationUs=%lld", (long long)durationUs));
}

void OsvStabStop() {
    std::shared_ptr<StabState> st;
    {
        std::lock_guard<std::mutex> g(gLife);
        st = gState;
        gState.reset();
    }
    if (!st) return;
    st->stop.store(true);
    callClose(st->vm, st->activity);
    if (!st->thread.joinable()) return;
    // The side reader can stay inside an SMB read after the socket close is
    // requested. Joining it here blocks the native looper, so the launcher
    // never resumes and Quest shows a black interstitial until ANR.
    auto joined = std::make_shared<std::atomic<bool>>(false);
    std::thread joiner([st, joined]() {
        if (st->thread.joinable()) st->thread.join();
        joined->store(true, std::memory_order_release);
    });
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(400);
    while (!joined->load(std::memory_order_acquire) && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    if (joined->load(std::memory_order_acquire)) {
        joiner.join();
    } else {
        Log::Write(Log::Level::Warning, "osv stab stop: reader still blocked, continuing exit");
        joiner.detach();
    }
}

void OsvStabNoteTiming(int64_t positionUs, int64_t durationUs) {
    std::shared_ptr<StabState> st;
    {
        std::lock_guard<std::mutex> g(gLife);
        st = gState;
    }
    if (!st) return;
    st->positionUs.store(positionUs);
    if (durationUs > 0) st->durationUs.store(durationUs);
}

void OsvStabAnchor(int64_t positionUs) {
    std::shared_ptr<StabState> st;
    {
        std::lock_guard<std::mutex> g(gLife);
        st = gState;
    }
    if (!st) return;
    bool expected = false;
    if (!st->anchored.compare_exchange_strong(expected, true)) return;
    if (positionUs < 0) positionUs = 0;
    st->anchorUs.store(positionUs);
    st->positionUs.store(positionUs);
}

bool OsvStabOpeningReady() {
    std::shared_ptr<StabState> st;
    {
        std::lock_guard<std::mutex> g(gLife);
        st = gState;
    }
    if (!st) return true;
    return st->openingReady.load();
}

bool OsvStabMatrix(int64_t positionUs, float colMajor16[16]) {
    std::shared_ptr<StabState> st;
    {
        std::lock_guard<std::mutex> g(gLife);
        st = gState;
    }
    if (!st || !colMajor16) return false;
    int n = st->frameCount.load();
    if (n <= 0) return false;
    int64_t pos = positionUs;
    if (pos < 0) pos = 0;
    int64_t d = st->durationUs.load();
    double f = d > 0 ? (double)pos / (double)d * n : (double)pos / 1e6 * 30.0;
    int fi = (int)std::llround(f);
    if (fi < 0) fi = 0;
    if (fi >= n) fi = n - 1;
    std::lock_guard<std::mutex> g(st->matMu);
    if (fi >= (int)st->mats.size() || !st->mats[fi].has) return false;
    std::memcpy(colMajor16, st->mats[fi].m, sizeof(float) * 16);
    return true;
}

#endif  // __ANDROID__
