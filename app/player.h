#pragma once
#include <stdio.h>
#include <stdlib.h>
#include <string>
#include <thread>
#include <memory>
#include <atomic>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <android/native_window.h>
#include "oboe/Oboe.h"
#include <cstdint>
#include <vector>

typedef struct MediaFrame_tag {
    MediaFrame_tag() : pts(0), width(0), height(0), data(nullptr) {}
    uint64_t pts;
    int32_t width;
    int32_t height;
    uint8_t* data;
} MediaFrame;

struct VideoSurfaceSync {
    std::atomic<int> queued[2];
    std::atomic<bool> drain;
    std::atomic<bool> inStereoRender;
    VideoSurfaceSync() : drain(false), inStereoRender(false) {
        queued[0] = 0;
        queued[1] = 0;
    }
};

class CPlayer {
public:
    CPlayer();
    ~CPlayer();

    bool setDataSource(const char* source, int32_t& videoWidth, int32_t& videoHeight);
    bool setDataSourceFd(int fd, int64_t offset, int64_t length, int32_t& videoWidth, int32_t& videoHeight);
    bool start(ANativeWindow* leftWin, ANativeWindow* rightWin, VideoSurfaceSync* sync);
    bool stop();

    int64_t getDurationUs() const { return mDurationUs.load(); }
    int64_t getPositionUs() const { return mPositionUs.load(); }
    /**
     * Furthest position reached this session, for the launcher's watched bar.
     * Set to the duration once a full pass loops back to 0, so a looping replay
     * cannot make an already watched video look unwatched.
     */
    int64_t getMaxPositionUs() const { return mMaxPositionUs.load(); }
    /** Container or measured frame rate. 0 until known. */
    float getFrameRate() const { return mFrameRate.load(); }
    uint32_t getWorkerTid() const { return mWorkerTid.load(); }
    /** Queued seek, or -1 when the worker has already taken it. */
    int64_t getSeekTargetUs() const { return mSeekTargetUs.load(); }
    float getVolume() const { return mVolume.load(); }
    bool isPaused() const { return mPaused.load(); }
    void togglePause();

    float getRate() const { return mRate.load(); }
    bool isSlowMotion() const { return mRate.load() < 0.5f; }
    void toggleSlowMotion();

    void setVolume(float v);
    /** Compositor shows each buffer at its PTS. Do not drop or delay frames in the app. */
    void setCompositorPaced(bool on) { mCompositorPaced.store(on); }
    void seekToUs(int64_t us);
    void seekRelativeUs(int64_t deltaUs);
    /** Pin the media clock to the current frame (used while SMB rebuffer holds a read). */
    void snapClockToPosition();

private:
    bool openExtractor(int fd, int64_t offset, int64_t length, int32_t& videoWidth, int32_t& videoHeight);
    bool openExtractorUrl(const char* url, int32_t& videoWidth, int32_t& videoHeight);
    bool scanTracks(int32_t& videoWidth, int32_t& videoHeight);
    void runStereo(ANativeWindow* leftWin, ANativeWindow* rightWin);
    /** Publish a new playhead position and ratchet the high-water mark. */
    void notePositionUs(int64_t us);

    AMediaExtractor* mProbeExtractor;
    std::string mUrl;
    int32_t mFd;
    int64_t mOffset;
    int64_t mLength;
    bool mOwnFd;
    std::thread mWorker;
    std::atomic<bool> mStarted;
    std::atomic<bool> mStop;
    std::atomic<int64_t> mClockT0Us;
    std::atomic<bool> mClockOn;
    std::atomic<int64_t> mDurationUs;
    std::atomic<int64_t> mPositionUs;
    std::atomic<int64_t> mMaxPositionUs;
    std::atomic<int64_t> mSeekTargetUs;
    std::atomic<bool> mPaused;
    std::atomic<float> mRate;  // 1.0 normal, 0.2 slow-mo
    std::atomic<float> mVolume;
    std::atomic<float> mFrameRate{0.f};
    std::atomic<uint32_t> mWorkerTid{0};
    std::atomic<bool> mCompositorPaced{false};
    std::atomic<oboe::AudioStream*> mActiveAudioStream{nullptr};
    VideoSurfaceSync* mSync;
    int32_t mHevcTrack[2];
    std::string mVideoMime[2];
    int32_t mAudioTrack;
    int mHevcCount;
};

/** VR180 still photo (RGBA, top row first). Copied; safe to call off the GL thread. */
void EnqueueStillImage(int w, int h, const uint8_t* rgba, size_t bytes);
/** Returns true once. Graphics thread uploads the pixels. */
bool TakePendingStillImage(std::vector<uint8_t>& rgba, int& w, int& h);
