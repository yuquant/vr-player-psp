// Copyright (c) 2017-2022 The Khronos Group Inc.
//
// SPDX-License-Identifier: Apache-2.0

#include "pch.h"
#include "common.h"
#include "geometry.h"
#include "graphicsplugin.h"
#include "options.h"
#include "osv_stab.h"

#ifdef XR_USE_GRAPHICS_API_OPENGL_ES

#include "common/gfxwrapper_opengl.h"
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/native_window_jni.h>
#include <cstring>
#include <cmath>
#include <cstdio>
#include <algorithm>
#include <chrono>
#include <string>
#include <vector>
#include <time.h>
#include <sys/system_properties.h>
#include <common/xr_linear.h>

namespace {
constexpr float DarkSlateGray[] = {0.01f, 0.01f, 0.01f, 1.0f};

// Head-locked HUD in NDC-ish space after perspective divide (x,y ≈ tan(angle)/tan(fov)).
// Transport sits in the lower view. kHudTransportDy shifts the whole strip up/down:
// 0 = view centre, negative = lower. -0.18 put the button row near the bottom edge of
// the screen (hard to look at without tilting the head down), so the strip now sits a
// few degrees higher (~6° at the 1.5 m HUD distance); go toward 0 to raise it further.
// kHudButtonsExtraDy pushes times/buttons further below the progress (fewer mis-taps).
constexpr float kHudProgressL = -0.55f;
constexpr float kHudProgressR = 0.55f;
constexpr float kHudProgressB = -0.38f;
constexpr float kHudProgressT = -0.36f;
constexpr float kHudTransportDy = -0.05f;
constexpr float kHudButtonsExtraDy = -0.05f;
constexpr float kHudControlsDy = kHudTransportDy + kHudButtonsExtraDy;
constexpr int64_t kSeekStepUs = 10 * 1000000LL;
// A flick steps once. Continuous scrub starts only after the stick is held.
constexpr float kSeekHoldBeforeRepeatSec = 0.40f;
// Media seconds per real second while held. Between the old 30–180 and the slower 8–24.
constexpr float kSeekContinuousMinUs = 16.f * 1000000.f;
constexpr float kSeekContinuousMaxUs = 60.f * 1000000.f;
constexpr float kHudShowSeconds = 4.0f;
// Stick scrub hint stays up briefly after the thumbstick returns to center.
constexpr float kScrubHintSeconds = 1.15f;
// Overflow ⋮ sits after the rightmost transport control (volume on video, next on photo).
constexpr float kHudMoreVideoL = 0.320f;
constexpr float kHudMoreVideoR = 0.370f;
constexpr float kHudMorePhotoL = 0.145f;
constexpr float kHudMorePhotoR = 0.195f;

// Play-mode toggle on the empty left end of the button row, between the start time
// ("00:00" ends around -0.42) and the prev button (-0.115). One square button (same
// size as prev/next) with a repeat glyph: "1" inside = loop the current video/clip,
// no "1" = auto-play the next one. Tap the button to flip the state.
constexpr float kHudPlayModeL = -0.400f;
constexpr float kHudPlayModeR = -0.350f;
// A normal video counts as finished a moment before its duration so the hand-off to the
// next file happens before the decoder's own EOS loop snaps the playhead back to 0.
constexpr int64_t kAutoNextLeadUs = 200000;

// Translucent gray plate behind the transport strip. The HUD glyphs are white, so on a
// bright video frame (snow, sky, white walls, a document) they were nearly invisible.
// The plate spans the full strip (times at both ends of the progress bar) and stays
// see-through so the video behind it is still readable.
constexpr float kHudBackdropL = -0.595f;
constexpr float kHudBackdropR = 0.595f;
constexpr float kHudBackdropPadT = 0.045f;
constexpr float kHudBackdropPadB = 0.035f;
constexpr float kHudBackdropGrayR = 0.14f;
constexpr float kHudBackdropGrayG = 0.14f;
constexpr float kHudBackdropGrayB = 0.16f;
constexpr float kHudBackdropAlpha = 0.62f;

// Current file name centered above the progress bar. The string is rasterized as one
// line by Java and ellipsized to kHudTitleMaxW, so a long camera / SMB name can never
// spill past the plate. kHudTitleLineH is the font line box in HUD local units:
// ascent+descent ≈ 1.17 em and the cap height behind kHudTitleGlyphH is ≈ 0.71 em.
// The plate grows upward by one title row so the text keeps its backing.
constexpr float kHudTitleGlyphH = 0.024f;
constexpr float kHudTitleLineH = 0.043f;
constexpr float kHudTitleGap = 0.009f;
constexpr float kHudTitlePadT = 0.012f;
constexpr float kHudTitleMaxW = 1.12f;

// In-VR delete confirmation. HUD overflow → Delete used to unlink immediately (and,
// for videos, leave VR before the user could change their mind). It now opens this
// modal panel with the same wording as the browser's delete dialog: a title, the
// wrapped "Delete <name>? This cannot be undone." message and Cancel / Delete buttons.
// The panel floats above the transport strip, which stays visible behind a scrim.
//
// All dialog geometry and font sizes below are authored at the original design size and
// multiplied by kHudDialogScale, so the whole popup (panel, buttons, text) can be sized
// with one number. 0.5 = half the original size.
constexpr float kHudDialogScale = 0.5f;
constexpr float kHudDialogL = -0.46f * kHudDialogScale;
constexpr float kHudDialogR = 0.46f * kHudDialogScale;
constexpr float kHudDialogB = -0.30f * kHudDialogScale;
constexpr float kHudDialogT = 0.24f * kHudDialogScale;
constexpr float kHudDialogBtnB = -0.25f * kHudDialogScale;
constexpr float kHudDialogBtnH = 0.085f * kHudDialogScale;
constexpr float kHudDialogCancelL = -0.315f * kHudDialogScale;
constexpr float kHudDialogCancelR = -0.035f * kHudDialogScale;
constexpr float kHudDialogDeleteL = 0.035f * kHudDialogScale;
constexpr float kHudDialogDeleteR = 0.315f * kHudDialogScale;
// Message block: between the title rule and the buttons, centered on both axes.
constexpr float kHudDialogMsgT = 0.128f * kHudDialogScale;
constexpr float kHudDialogMsgPadX = 0.04f * kHudDialogScale;
constexpr float kHudDialogMsgGlyphH = 0.032f * kHudDialogScale;
constexpr int kHudDialogMsgMaxLines = 4;
// Font sizes / internal spacing also follow kHudDialogScale.
constexpr float kHudDialogTitleGlyphH = 0.050f * kHudDialogScale;
constexpr float kHudDialogBtnGlyphH = 0.034f * kHudDialogScale;
constexpr float kHudDialogRuleInset = 0.03f * kHudDialogScale;
constexpr float kHudDialogRuleGap = 0.006f * kHudDialogScale;
constexpr float kHudDialogRuleThick = 0.003f * kHudDialogScale;
constexpr float kHudDialogTitleDy = 0.058f * kHudDialogScale;
constexpr float kHudDialogMsgBottomGap = 0.020f * kHudDialogScale;
constexpr float kHudDialogBtnHoverPad = 0.008f * kHudDialogScale;
constexpr float kHudDialogHitPad = 0.010f * kHudDialogScale;
constexpr float kHudDialogPanelHitPad = 0.020f * kHudDialogScale;

// Shorts (curated clips). Holding the trigger without aiming at a HUD control marks
// the range; a pulsing red heart at the lower right confirms the recording. Saved
// ranges are painted red on the progress bar, and a long press on one asks to delete.
constexpr float kShortMarkHoldSec = 0.55f;
constexpr int64_t kShortMinUs = 600000;  // shorter than this is a HUD tap, not a clip
constexpr float kShortDeleteHoldSec = 0.55f;
// Clip loop: rewind to the clip start instead of stopping. Ranges shorter than this
// would seek almost every frame, so they keep the old pause-at-end behavior.
constexpr int64_t kShortLoopMinRangeUs = 300000;
constexpr float kShortMarkHeartHalf = 0.045f;
constexpr float kShortRedR = 0.92f;
constexpr float kShortRedG = 0.17f;
constexpr float kShortRedB = 0.16f;
// Red clip ranges on the progress bars. Half transparent: a long run of clips must
// not hide the playhead or the track underneath it.
constexpr float kShortRedAlpha = 0.20f;
// The range currently being marked is drawn a little lighter than saved clips.
constexpr float kShortMarkRedAlpha = kShortRedAlpha * 0.80f;

XrVector3f QuatRotate(const XrQuaternionf& q, const XrVector3f& v) {
    const XrVector3f u{q.x, q.y, q.z};
    const float s = q.w;
    const XrVector3f cross1{u.y * v.z - u.z * v.y, u.z * v.x - u.x * v.z, u.x * v.y - u.y * v.x};
    const XrVector3f cross2{u.y * cross1.z - u.z * cross1.y, u.z * cross1.x - u.x * cross1.z,
                            u.x * cross1.y - u.y * cross1.x};
    return XrVector3f{v.x + 2.f * (s * cross1.x + cross2.x), v.y + 2.f * (s * cross1.y + cross2.y),
                      v.z + 2.f * (s * cross1.z + cross2.z)};
}

XrQuaternionf QuatConjugate(const XrQuaternionf& q) {
    return XrQuaternionf{-q.x, -q.y, -q.z, q.w};
}

XrVector3f VecSub(const XrVector3f& a, const XrVector3f& b) {
    return XrVector3f{a.x - b.x, a.y - b.y, a.z - b.z};
}

static const char* s_uiVertexShader = R"_(
    #version 300 es
    uniform mat4 uMVP;
    out vec2 vPos;
    void main() {
        float x = -1.0 + float((gl_VertexID & 1) << 2);
        float y = -1.0 + float((gl_VertexID & 2) << 1);
        vPos = vec2(x, y);
        gl_Position = uMVP * vec4(x, y, 0.0, 1.0);
    }
)_";

static const char* s_uiFragmentShader = R"_(
    #version 300 es
    precision highp float;
    in vec2 vPos;
    uniform vec4 uColor;
    uniform vec4 uRect; // L, R, B, T
    uniform float uRadius; // radius
    uniform float uAspect; // screen aspect
    uniform int uMode; // 0=Rect … 9=Speaker, 10=MoreDots, 11=Trash, 12=LabelTex, 13=Repeat
    // Heart (mode 6): uTimeFmt 1=filled, 0=outline
    uniform int uTimeSec; 
    uniform int uTimeFmt; // 0=MM:SS, 1=HH:MM:SS, 2=plain int / speed
    uniform sampler2D uUiTex;
    layout(location = 0) out vec4 outColor;
    
    // 3x5 font for 0-9 and colon
    // const int font[11] = int[](0x75557, 0x26227, 0x71747, 0x71717, 0x55711, 0x74717, 0x74757, 0x71244, 0x75757, 0x75717, 0x02020);

    // Distance to line segment
    float dSeg(vec2 p, vec2 a, vec2 b) {
        vec2 pa = p - a, ba = b - a;
        float h = clamp(dot(pa, ba)/dot(ba, ba), 0.0, 1.0);
        return length(pa - ba * h);
    }

    void main() {
        if (vPos.x < uRect.x || vPos.x > uRect.y || vPos.y < uRect.z || vPos.y > uRect.w) discard;
        vec2 center = vec2((uRect.x + uRect.y) * 0.5, (uRect.z + uRect.w) * 0.5);
        vec2 halfSize = vec2((uRect.y - uRect.x) * 0.5, (uRect.w - uRect.z) * 0.5);
        vec2 p = vPos - center;
        p.x *= uAspect;
        halfSize.x *= uAspect;
        
        if (uMode == 0) {
            // Rect
            float d = length(max(abs(p) - (halfSize - uRadius), 0.0)) - uRadius;
            if (d > 0.0) discard;
            float alpha = smoothstep(0.002, -0.002, d);
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        } else if (uMode == 1) {
            // Play (Triangle pointing right)
            float hw = halfSize.x;
            float hh = halfSize.y;
            float slope = hh / (1.5 * hw);
            float max_y = slope * (hw - p.x);
            if (p.x < -hw * 0.7 || p.x > hw || abs(p.y) > max_y) discard;
            outColor = uColor;
        } else if (uMode == 2) {
            // Pause (Two vertical bars)
            float barW = halfSize.x * 0.35;
            if (abs(p.y) > halfSize.y * 0.8) discard;
            if (abs(p.x) < barW * 0.5 || abs(p.x) > halfSize.x * 0.7) discard;
            outColor = uColor;
        } else if (uMode == 3) {
            // 7-Segment Digital Time (fmt 0=MM:SS, 1=HH:MM:SS, 2=plain integer)
            // fmt 2 uses the same 5-slot grid as MM:SS so glyph size matches the video HUD.
            vec2 uv = (vPos - vec2(uRect.x, uRect.z)) / vec2(uRect.y - uRect.x, uRect.w - uRect.z);
            int chars = (uTimeFmt == 1) ? 8 : 5;
            float totalW = float(chars * 3 + (chars - 1)); // 3 units per char, 1 unit space
            vec2 px = uv * vec2(totalW, 5.0);
            
            int charIdx = int(px.x / 4.0);
            float localX = px.x - float(charIdx * 4);
            if (localX > 3.0) discard; // space between chars
            if (charIdx >= chars) discard;
            
            int c = 0;
            if (uTimeFmt == 1) {
                // HH:MM:SS
                if (charIdx == 0) c = (uTimeSec / 36000) % 10;
                else if (charIdx == 1) c = (uTimeSec / 3600) % 10;
                else if (charIdx == 2) c = 10; // colon
                else if (charIdx == 3) c = (uTimeSec / 600) % 6;
                else if (charIdx == 4) c = (uTimeSec / 60) % 10;
                else if (charIdx == 5) c = 10;
                else if (charIdx == 6) c = (uTimeSec / 10) % 6;
                else if (charIdx == 7) c = uTimeSec % 10;
            } else if (uTimeFmt == 2) {
                // Plain integer, left-aligned in the MM:SS 5-slot grid
                int plainV = uTimeSec;
                if (plainV < 0) plainV = 0;
                if (plainV > 9999) plainV = 9999;
                int plainDigits = 1;
                if (plainV >= 1000) plainDigits = 4;
                else if (plainV >= 100) plainDigits = 3;
                else if (plainV >= 10) plainDigits = 2;
                if (charIdx >= plainDigits) discard;
                if (plainDigits == 1) c = plainV;
                else if (plainDigits == 2) c = (charIdx == 0) ? (plainV / 10) : (plainV % 10);
                else if (plainDigits == 3) {
                    if (charIdx == 0) c = plainV / 100;
                    else if (charIdx == 1) c = (plainV / 10) % 10;
                    else c = plainV % 10;
                } else {
                    if (charIdx == 0) c = plainV / 1000;
                    else if (charIdx == 1) c = (plainV / 100) % 10;
                    else if (charIdx == 2) c = (plainV / 10) % 10;
                    else c = plainV % 10;
                }
            } else {
                // MM:SS
                if (charIdx == 0) c = (uTimeSec / 600) % 10;
                else if (charIdx == 1) c = (uTimeSec / 60) % 10;
                else if (charIdx == 2) c = 10; // colon
                else if (charIdx == 3) c = (uTimeSec / 10) % 6;
                else if (charIdx == 4) c = uTimeSec % 10;
            }
            
            float d = 100.0;
            vec2 cp = vec2(localX, px.y);
            
            if (c == 10) {
                // colon
                d = min(d, length(cp - vec2(1.5, 1.5)));
                d = min(d, length(cp - vec2(1.5, 3.5)));
            } else {
                // 7-segment bitmask: 0x3F=0, 0x06=1, 0x5B=2, 0x4F=3, 0x66=4, 0x6D=5, 0x7D=6, 0x07=7, 0x7F=8, 0x6F=9
                int[] segs = int[](0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F);
                int mask = segs[c];
                
                // Y goes down in our logic if (0,0) is bottom, but uv y=0 is bottom
                // So Y=5 is top, Y=0 is bottom
                if ((mask & 1) != 0) d = min(d, dSeg(cp, vec2(0.5, 4.5), vec2(2.5, 4.5))); // A (Top)
                if ((mask & 2) != 0) d = min(d, dSeg(cp, vec2(2.5, 2.75), vec2(2.5, 4.25))); // B (TR)
                if ((mask & 4) != 0) d = min(d, dSeg(cp, vec2(2.5, 0.75), vec2(2.5, 2.25))); // C (BR)
                if ((mask & 8) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.5), vec2(2.5, 0.5))); // D (Bot)
                if ((mask & 16) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.75), vec2(0.5, 2.25))); // E (BL)
                if ((mask & 32) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.75), vec2(0.5, 4.25))); // F (TL)
                if ((mask & 64) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.5), vec2(2.5, 2.5))); // G (Mid)
            }
            
            float thickness = 0.22;
            float alpha = smoothstep(thickness, thickness - 0.12, d);
            if (alpha < 0.01) discard;
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        } else if (uMode == 4) {
            // Buffer speed: "12.3 MB/s"  (uTimeSec = MB/s * 10)
            vec2 uv = (vPos - vec2(uRect.x, uRect.z)) / vec2(uRect.y - uRect.x, uRect.w - uRect.z);
            int v = clamp(uTimeSec, 0, 9999);
            // Layout: [d][d][.][d][ ][M][B][/][s]  or [d][.][d][ ][M][B][/][s]
            bool twoInt = v >= 100;
            int chars = twoInt ? 9 : 8;
            float totalW = float(chars * 3 + (chars - 1));
            vec2 px = uv * vec2(totalW, 5.0);
            int charIdx = int(px.x / 4.0);
            float localX = px.x - float(charIdx * 4);
            if (localX > 3.0) discard;
            if (charIdx >= chars) discard;

            int c = 0; // 0-9 digit, 10=dot, 11=M, 12=B, 13=/, 14=s, 15=space(skip)
            if (twoInt) {
                if (charIdx == 0) c = (v / 100) % 10;
                else if (charIdx == 1) c = (v / 10) % 10;
                else if (charIdx == 2) c = 10;
                else if (charIdx == 3) c = v % 10;
                else if (charIdx == 4) c = 15;
                else if (charIdx == 5) c = 11;
                else if (charIdx == 6) c = 12;
                else if (charIdx == 7) c = 13;
                else c = 14;
            } else {
                if (charIdx == 0) c = (v / 10) % 10;
                else if (charIdx == 1) c = 10;
                else if (charIdx == 2) c = v % 10;
                else if (charIdx == 3) c = 15;
                else if (charIdx == 4) c = 11;
                else if (charIdx == 5) c = 12;
                else if (charIdx == 6) c = 13;
                else c = 14;
            }
            if (c == 15) discard;

            float d = 100.0;
            vec2 cp = vec2(localX, px.y);
            if (c == 10) {
                d = length(cp - vec2(1.5, 0.6));
            } else if (c <= 9) {
                int[] segs = int[](0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F);
                int mask = segs[c];
                if ((mask & 1) != 0) d = min(d, dSeg(cp, vec2(0.5, 4.5), vec2(2.5, 4.5)));
                if ((mask & 2) != 0) d = min(d, dSeg(cp, vec2(2.5, 2.75), vec2(2.5, 4.25)));
                if ((mask & 4) != 0) d = min(d, dSeg(cp, vec2(2.5, 0.75), vec2(2.5, 2.25)));
                if ((mask & 8) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.5), vec2(2.5, 0.5)));
                if ((mask & 16) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.75), vec2(0.5, 2.25)));
                if ((mask & 32) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.75), vec2(0.5, 4.25)));
                if ((mask & 64) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.5), vec2(2.5, 2.5)));
            } else if (c == 11) {
                // M
                d = min(d, dSeg(cp, vec2(0.4, 0.5), vec2(0.4, 4.5)));
                d = min(d, dSeg(cp, vec2(2.6, 0.5), vec2(2.6, 4.5)));
                d = min(d, dSeg(cp, vec2(0.4, 4.5), vec2(1.5, 2.4)));
                d = min(d, dSeg(cp, vec2(2.6, 4.5), vec2(1.5, 2.4)));
            } else if (c == 12) {
                // B (approx 8)
                int mask = 0x7F;
                if ((mask & 1) != 0) d = min(d, dSeg(cp, vec2(0.5, 4.5), vec2(2.5, 4.5)));
                if ((mask & 2) != 0) d = min(d, dSeg(cp, vec2(2.5, 2.75), vec2(2.5, 4.25)));
                if ((mask & 4) != 0) d = min(d, dSeg(cp, vec2(2.5, 0.75), vec2(2.5, 2.25)));
                if ((mask & 8) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.5), vec2(2.5, 0.5)));
                if ((mask & 16) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.75), vec2(0.5, 2.25)));
                if ((mask & 32) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.75), vec2(0.5, 4.25)));
                if ((mask & 64) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.5), vec2(2.5, 2.5)));
            } else if (c == 13) {
                // /
                d = min(d, dSeg(cp, vec2(0.6, 0.5), vec2(2.4, 4.5)));
            } else if (c == 14) {
                // s (approx 5)
                int mask = 0x6D;
                if ((mask & 1) != 0) d = min(d, dSeg(cp, vec2(0.5, 4.5), vec2(2.5, 4.5)));
                if ((mask & 8) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.5), vec2(2.5, 0.5)));
                if ((mask & 16) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.75), vec2(0.5, 2.25)));
                if ((mask & 32) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.75), vec2(0.5, 4.25)));
                if ((mask & 64) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.5), vec2(2.5, 2.5)));
                if ((mask & 2) != 0) d = min(d, dSeg(cp, vec2(2.5, 2.75), vec2(2.5, 4.25)));
                if ((mask & 4) != 0) d = min(d, dSeg(cp, vec2(2.5, 0.75), vec2(2.5, 2.25)));
            }
            float thickness = 0.22;
            float alpha = smoothstep(thickness, thickness - 0.12, d);
            if (alpha < 0.01) discard;
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        } else if (uMode == 5) {
            // Slow-mo label "0.2x"
            vec2 uv = (vPos - vec2(uRect.x, uRect.z)) / vec2(uRect.y - uRect.x, uRect.w - uRect.z);
            int chars = 4;
            float totalW = float(chars * 3 + (chars - 1));
            vec2 px = uv * vec2(totalW, 5.0);
            int charIdx = int(px.x / 4.0);
            float localX = px.x - float(charIdx * 4);
            if (localX > 3.0) discard;
            if (charIdx >= chars) discard;

            int c = 0; // 0-9 digit, 10=dot, 11=x
            if (charIdx == 0) c = 0;
            else if (charIdx == 1) c = 10;
            else if (charIdx == 2) c = 2;
            else c = 11;

            float d = 100.0;
            vec2 cp = vec2(localX, px.y);
            if (c == 10) {
                d = length(cp - vec2(1.5, 0.6));
            } else if (c <= 9) {
                int[] segs = int[](0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F);
                int mask = segs[c];
                if ((mask & 1) != 0) d = min(d, dSeg(cp, vec2(0.5, 4.5), vec2(2.5, 4.5)));
                if ((mask & 2) != 0) d = min(d, dSeg(cp, vec2(2.5, 2.75), vec2(2.5, 4.25)));
                if ((mask & 4) != 0) d = min(d, dSeg(cp, vec2(2.5, 0.75), vec2(2.5, 2.25)));
                if ((mask & 8) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.5), vec2(2.5, 0.5)));
                if ((mask & 16) != 0) d = min(d, dSeg(cp, vec2(0.5, 0.75), vec2(0.5, 2.25)));
                if ((mask & 32) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.75), vec2(0.5, 4.25)));
                if ((mask & 64) != 0) d = min(d, dSeg(cp, vec2(0.5, 2.5), vec2(2.5, 2.5)));
            } else {
                // x
                d = min(d, dSeg(cp, vec2(0.5, 0.5), vec2(2.5, 4.5)));
                d = min(d, dSeg(cp, vec2(0.5, 4.5), vec2(2.5, 0.5)));
            }
            float thickness = 0.22;
            float alpha = smoothstep(thickness, thickness - 0.12, d);
            if (alpha < 0.01) discard;
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        } else if (uMode == 6) {
            // Heart SDF (Inigo Quilez). uTimeFmt: 1=filled red heart, 0=hollow outline.
            vec2 q = p / max(min(halfSize.x, halfSize.y), 0.001);
            q *= 1.2;
            q.y -= 0.18;
            float ax = abs(q.x);
            float d;
            if (q.y + ax > 1.0) {
                d = length(vec2(ax, q.y) - vec2(0.25, 0.75)) - 0.35355339;
            } else {
                float h = 0.5 * max(ax + q.y, 0.0);
                d = sqrt(min(dot(vec2(ax, q.y) - vec2(0.0, 1.0), vec2(ax, q.y) - vec2(0.0, 1.0)),
                             dot(vec2(ax, q.y) - vec2(h, h), vec2(ax, q.y) - vec2(h, h))))
                    * sign(ax - q.y);
            }
            float alpha;
            if (uTimeFmt == 0) {
                // Hollow: stroke around the heart edge
                alpha = smoothstep(0.10, 0.04, abs(d));
            } else {
                alpha = smoothstep(0.03, -0.02, d);
            }
            if (alpha < 0.01) discard;
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        } else if (uMode == 7 || uMode == 8) {
            // Skip prev |◀  (7)  /  skip next ▶|  (8) — bar + triangle, unlike single play ▶
            float hw = halfSize.x;
            float hh = halfSize.y;
            bool isPrev = (uMode == 7);
            // Vertical end-cap bar
            float barHalfW = hw * 0.14;
            float barX = isPrev ? (-hw * 0.78) : (hw * 0.78);
            bool inBar = abs(p.x - barX) <= barHalfW && abs(p.y) <= hh * 0.82;
            // Compact triangle (smaller than play)
            float triCenterX = isPrev ? (hw * 0.12) : (-hw * 0.12);
            float triHw = hw * 0.55;
            float triHh = hh * 0.78;
            float lx = p.x - triCenterX;
            float slope = triHh / (1.4 * triHw);
            bool inTri = false;
            if (isPrev) {
                float max_y = slope * (triHw + lx);
                inTri = (lx <= triHw * 0.85) && (lx >= -triHw) && (abs(p.y) <= max_y);
            } else {
                float max_y = slope * (triHw - lx);
                inTri = (lx >= -triHw * 0.85) && (lx <= triHw) && (abs(p.y) <= max_y);
            }
            if (!inBar && !inTri) discard;
            outColor = uColor;
        } else if (uMode == 9) {
            // Speaker. uTimeSec = volume 0..100. Zero draws a slash.
            float hw = halfSize.x;
            float hh = halfSize.y;
            bool on = false;
            if (p.x > -hw * 0.95 && p.x < -hw * 0.35 && abs(p.y) < hh * 0.34) on = true;
            if (p.x >= -hw * 0.35 && p.x <= hw * 0.15) {
                float t = clamp((p.x + hw * 0.35) / (hw * 0.50), 0.0, 1.0);
                if (abs(p.y) < mix(hh * 0.34, hh * 0.82, t)) on = true;
            }
            if (uTimeSec > 4 && p.x > hw * 0.18) {
                float d1 = abs(length(p - vec2(-hw * 0.05, 0.0)) - hh * 0.72);
                if (d1 < hh * 0.11) on = true;
            }
            if (uTimeSec > 45 && p.x > hw * 0.42) {
                float d2 = abs(length(p - vec2(-hw * 0.15, 0.0)) - hh * 1.15);
                if (d2 < hh * 0.10) on = true;
            }
            if (uTimeSec <= 2) {
                float d = dSeg(p, vec2(-hw * 0.85, -hh * 0.75), vec2(hw * 0.85, hh * 0.75));
                if (d < hh * 0.12) on = true;
            }
            if (!on) discard;
            outColor = uColor;
        } else if (uMode == 10) {
            // Vertical overflow ⋮ — three dots stacked
            float hw = halfSize.x;
            float hh = halfSize.y;
            float r = min(hw * 0.55, hh * 0.14);
            float d = 100.0;
            d = min(d, length(p - vec2(0.0, hh * 0.62)) - r);
            d = min(d, length(p - vec2(0.0, 0.0)) - r);
            d = min(d, length(p - vec2(0.0, -hh * 0.62)) - r);
            float alpha = smoothstep(0.002, -0.002, d);
            if (alpha < 0.01) discard;
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        } else if (uMode == 11) {
            // "删除" label: two 7-seg-ish blocks spelling via timeFmt unused;
            // Drawn as trash-can icon (lid + body) — Chinese text sits in a textured overlay when available.
            float hw = halfSize.x;
            float hh = halfSize.y;
            bool on = false;
            // Lid
            if (abs(p.x) < hw * 0.72 && p.y > hh * 0.42 && p.y < hh * 0.62) on = true;
            if (abs(p.x) < hw * 0.22 && p.y > hh * 0.58 && p.y < hh * 0.78) on = true;
            // Body
            if (p.y > -hh * 0.72 && p.y < hh * 0.38) {
                float edge = mix(hw * 0.55, hw * 0.70, (p.y + hh * 0.72) / (hh * 1.1));
                if (abs(p.x) < edge && abs(p.x) > edge - hw * 0.14) on = true;
                if (abs(p.x) < hw * 0.12 && abs(p.x) > hw * 0.02) on = true;
                if (p.y < -hh * 0.55 && abs(p.x) < edge) on = true;
            }
            if (!on) discard;
            outColor = uColor;
        } else if (uMode == 12) {
            // Sample HUD label texture (e.g. Chinese "删除"). uColor tints.
            // Android bitmap rows are top-first; flip V so glyphs match mode-3 time text.
            vec2 uv = (vPos - vec2(uRect.x, uRect.z)) / vec2(uRect.y - uRect.x, uRect.w - uRect.z);
            vec4 t = texture(uUiTex, vec2(uv.x, 1.0 - uv.y));
            if (t.a < 0.05) discard;
            outColor = vec4(uColor.rgb, uColor.a * t.a);
        } else if (uMode == 13) {
            // HUD play-mode button: a repeat (loop) glyph drawn as two arrow arcs.
            // uTimeFmt == 1 adds a "1" in the middle (repeat the current video / clip);
            // 0 leaves it out (auto-play the next one).
            float s = max(min(halfSize.x, halfSize.y), 0.001);
            vec2 q = p / s;                       // square icon space, |q| <= 1 at the rect edge
            const float pi = 3.14159265;
            float rc = 0.62;                      // ring radius
            float st = 0.070;                     // stroke half-thickness
            float gap = 0.32;                      // opening at each arrow (radians)
            float r = length(q);
            float ang = atan(q.y, q.x);
            float d = 1e3;
            if (ang > gap && ang < pi - gap) d = abs(r - rc) - st;           // top arc
            else if (ang < -gap && ang > -(pi - gap)) d = abs(r - rc) - st;  // bottom arc
            // Chevron arrowheads at the two open ends, both pointing the way the loop turns.
            vec2 topEnd = rc * vec2(cos(pi - gap), sin(pi - gap));
            vec2 botEnd = rc * vec2(cos(-gap), sin(-gap));
            vec2 topDir = vec2(-sin(pi - gap), cos(pi - gap));
            vec2 botDir = vec2(-sin(-gap), cos(-gap));
            vec2 topTip = topEnd + topDir * 0.17;
            vec2 botTip = botEnd + botDir * 0.17;
            vec2 topN = vec2(-topDir.y, topDir.x);
            vec2 botN = vec2(-botDir.y, botDir.x);
            d = min(d, dSeg(q, topTip, topTip - topDir * 0.23 + topN * 0.16) - st);
            d = min(d, dSeg(q, topTip, topTip - topDir * 0.23 - topN * 0.16) - st);
            d = min(d, dSeg(q, botTip, botTip - botDir * 0.23 + botN * 0.16) - st);
            d = min(d, dSeg(q, botTip, botTip - botDir * 0.23 - botN * 0.16) - st);
            if (uTimeFmt == 1) {
                d = min(d, dSeg(q, vec2(0.0, -0.30), vec2(0.0, 0.32)) - 0.060);       // stem
                d = min(d, dSeg(q, vec2(-0.13, 0.175), vec2(0.0, 0.32)) - 0.060);     // flag
                d = min(d, dSeg(q, vec2(-0.11, -0.30), vec2(0.11, -0.30)) - 0.060);   // base
            }
            float alpha = smoothstep(0.035, -0.010, d);
            if (alpha < 0.01) discard;
            outColor = vec4(uColor.rgb, uColor.a * alpha);
        }
    }
)_";

static const char* s_vertexShader = R"_(

    #version 300 es
    layout(location = 0) in vec3 aPosition;
    layout(location = 1) in vec2 aTexCoord;
    uniform mat4 ModelViewProjection;
    out vec2 vTexCoord;
    out vec3 vObjPos;
    void main() {
        vTexCoord = aTexCoord;
        vObjPos = aPosition;
        gl_Position = ModelViewProjection * vec4(aPosition.x, aPosition.y, aPosition.z, 1.0);
    }
)_";

static const char* s_fragmentShader = R"_(
    #version 300 es
    #extension GL_OES_EGL_image_external_essl3 : enable
    #extension GL_OES_EGL_image_external : enable
    precision highp float;
    in vec2 vTexCoord;
    in vec3 vObjPos;
    uniform samplerExternalOES videoTex;
    uniform sampler2D uStillTex;
    uniform sampler2D uInterpPrev;
    uniform sampler2D uInterpCurr;
    uniform int uUseStill;
    uniform int uUseInterp;
    uniform float uInterpT;
    uniform mat4 uTexMatrix;
    uniform int uFisheye;
    uniform float uFisheyeHalfFov;
    uniform int uColorMode;
    uniform int uLimited;
    uniform float uExposure;
    uniform float uContrast;
    uniform float uGamma;
    uniform float uSat;
    uniform vec2 uUvScale;
    uniform vec2 uUvOffset;
    uniform mat4 uStab;
    uniform mat4 uStabPrev;
    uniform int uStabOn;
    layout(location = 0) out vec4 outColor;

    vec3 applyStab(mat4 stab, vec3 dir) {
        // Reference stabilizer rays are +Z forward; this mesh looks down -Z.
        vec3 d = vec3(dir.x, dir.y, -dir.z);
        d = mat3(stab) * d;
        return normalize(vec3(d.x, d.y, -d.z));
    }

    // Fisheye dir → UV in [0,1]; rOut > 1 means outside FOV.
    vec2 fisheyeUv(vec3 dir, float halfFov, out float rOut) {
        float theta = acos(clamp(-dir.z, -1.0, 1.0));
        rOut = theta / halfFov;
        // theta * (cos phi, sin phi) is exactly theta * normalize(dir.xy), so the
        // per-pixel atan/sin/cos are not needed. At the optical centre dir.xy is 0
        // and theta is 0; the clamp keeps that pixel at the centre instead of NaN.
        float lenXY = max(length(dir.xy), 1e-7);
        return vec2(0.5) + (0.5 * rOut / lenXY) * dir.xy;
    }

    // Pocket 3 D-Log M (Thatcher Freeman). 40% IRE -> 0.18 linear.
    vec3 dlogmToLinear(vec3 x) {
        const float xShift = -2.428226947784424;
        const float yShift = 0.9327186346054077;
        const float scale = 5.612990379333496;
        const float slope = 1.0151796340942383;
        const float slope2 = 1.8734303712844849;
        const float intercept = 0.5178895592689514;
        const float cut = 0.6034245491027832;
        const float midScale = 0.0145095;
        vec3 tmp = exp2(x * scale + yShift) + xShift;
        vec3 y = mix(tmp * slope + intercept, tmp * slope2, step(vec3(cut), tmp));
        return max(y * midScale, vec3(0.0));
    }

    // DJI D-Log cinema (colour-science / X7 whitepaper).
    vec3 dlogCinemaToLinear(vec3 x) {
        return mix((x - 0.0929) / 6.025,
                   (pow(vec3(10.0), 3.89616 * x - 2.27752) - 0.0108) / 0.9892,
                   step(vec3(0.14), x));
    }

    vec3 rec709Oetf(vec3 L) {
        L = max(L, vec3(0.0));
        return mix(4.5 * L, 1.099 * pow(L, vec3(0.45)) - 0.099, step(vec3(0.018), L));
    }

    vec3 gradeLinear(vec3 lin) {
        lin = max(lin, vec3(0.0)) * uExposure;
        float c = max(uContrast, 0.05);
        lin = pow(max(lin, vec3(1e-5)) / 0.18, vec3(c)) * 0.18;
        float y = dot(lin, vec3(0.2126, 0.7152, 0.0722));
        return mix(vec3(y), lin, uSat);
    }

    vec3 applyColor(vec3 rgb) {
        if (uLimited != 0) {
            // Soft limited expand — hard 10-bit stretch amplifies Quest decode grain.
            rgb = clamp((rgb - vec3(16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
        }
        vec3 outRgb = rgb;
        if (uColorMode == 0 || uColorMode == 5) {
            outRgb = rgb;
        } else if (uColorMode == 4) {
            outRgb = rec709Oetf(gradeLinear(dlogCinemaToLinear(rgb)));
        } else {
            vec3 lin = gradeLinear(dlogmToLinear(rgb));
            if (uColorMode == 1) {
                outRgb = clamp(lin, 0.0, 1.0);
            } else if (uColorMode == 2) {
                outRgb = rec709Oetf(lin);
            } else {
                outRgb = pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.4));
            }
        }
        // Default gamma is 1. Skip the extra pow on the ERP fill-rate path.
        if (abs(uGamma - 1.0) > 0.001) {
            outRgb = pow(max(outRgb, vec3(0.0)), vec3(max(uGamma, 0.05)));
        }
        return outRgb;
    }

    void main() {
        // Fallback only — the app always sets uFisheyeHalfFov (options.h
        // kOsvFisheyeHalfFovRad / kQ3uFisheyeHalfFovRad). Keep in sync with it.
        float halfFov = uFisheyeHalfFov > 0.1 ? uFisheyeHalfFov : 1.701696021;
        vec3 rgb;
        if (uUseInterp != 0 && uFisheye != 0) {
            // Slow-mo crossfade: each hist frame needs its own stab matrix.
            // Sharing curr's pose on prev made OSV/Q3U look unstabilized while blending.
            vec3 base = normalize(vObjPos);
            vec3 dirP = (uStabOn != 0) ? applyStab(uStabPrev, base) : base;
            vec3 dirC = (uStabOn != 0) ? applyStab(uStab, base) : base;
            float rP = 0.0;
            float rC = 0.0;
            vec2 uvP = fisheyeUv(dirP, halfFov, rP) * uUvScale + uUvOffset;
            vec2 uvC = fisheyeUv(dirC, halfFov, rC) * uUvScale + uUvOffset;
            float t = clamp(uInterpT, 0.0, 1.0);
            t = t * t * (3.0 - 2.0 * t);
            vec3 prevC = (rP > 1.0) ? vec3(0.0) : texture(uInterpPrev, uvP).rgb;
            vec3 currC = (rC > 1.0) ? vec3(0.0) : texture(uInterpCurr, uvC).rgb;
            rgb = mix(prevC, currC, t);
        } else {
            vec2 uv = vTexCoord;
            if (uFisheye != 0) {
                vec3 dir = normalize(vObjPos);
                if (uStabOn != 0) dir = applyStab(uStab, dir);
                float r = 0.0;
                uv = fisheyeUv(dir, halfFov, r);
                if (r > 1.0) {
                    outColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
            }
            uv = uv * uUvScale + uUvOffset;
            if (uUseStill != 0) {
                uv.y = 1.0 - uv.y;
                rgb = texture(uStillTex, uv).rgb;
            } else if (uUseInterp != 0) {
                // Non-fisheye fallback (should not hit for OSV/Q3U).
                float t = clamp(uInterpT, 0.0, 1.0);
                t = t * t * (3.0 - 2.0 * t);
                rgb = mix(texture(uInterpPrev, uv).rgb, texture(uInterpCurr, uv).rgb, t);
            } else {
                uv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
                rgb = texture(videoTex, uv).rgb;
            }
        }
        outColor = vec4(clamp(applyColor(rgb), 0.0, 1.0), 1.0);
    }
)_";

// Copy ExternalOES → RGBA2D with tex matrix (for slow-mo hist on fisheye path).
static const char* s_oesCopyFragmentShader = R"_(
    #version 300 es
    #extension GL_OES_EGL_image_external_essl3 : enable
    #extension GL_OES_EGL_image_external : enable
    precision highp float;
    in vec2 vUv;
    uniform samplerExternalOES videoTex;
    uniform mat4 uTexMatrix;
    layout(location = 0) out vec4 outColor;
    void main() {
        vec2 uv = (uTexMatrix * vec4(vUv, 0.0, 1.0)).xy;
        outColor = texture(videoTex, uv);
    }
)_";

// Unwrap circular fisheye into an Equirect2 compositor-layer image (lon/lat → fisheye UV).
static const char* s_equirectVertexShader = R"_(
    #version 300 es
    precision highp float;
    out vec2 vUv;
    void main() {
        vec2 pos = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
        gl_Position = vec4(pos * 2.0 - 1.0, 0.0, 1.0);
        vUv = pos;
    }
)_";

static const char* s_equirectFragmentShader = R"_(
    #version 300 es
    #extension GL_OES_EGL_image_external_essl3 : enable
    #extension GL_OES_EGL_image_external : enable
    precision highp float;
    in vec2 vUv;
    uniform samplerExternalOES videoTex;
    uniform mat4 uTexMatrix;
    uniform int uColorMode;
    uniform int uLimited;
    uniform float uExposure;
    uniform float uContrast;
    uniform float uGamma;
    uniform float uSat;
    uniform float uCentralH;
    uniform float uUpperV;
    uniform float uLowerV;
    // 0 = already-equirect blit (SBS ERP half); 1 = fisheye → equirect unwrap
    uniform int uUnwrapFisheye;
    uniform vec2 uUvScale;
    uniform vec2 uUvOffset;
    layout(location = 0) out vec4 outColor;

    vec3 dlogmToLinear(vec3 x) {
        const float xShift = -2.428226947784424;
        const float yShift = 0.9327186346054077;
        const float scale = 5.612990379333496;
        const float slope = 1.0151796340942383;
        const float slope2 = 1.8734303712844849;
        const float intercept = 0.5178895592689514;
        const float cut = 0.6034245491027832;
        const float midScale = 0.0145095;
        vec3 tmp = exp2(x * scale + yShift) + xShift;
        vec3 y = mix(tmp * slope + intercept, tmp * slope2, step(vec3(cut), tmp));
        return max(y * midScale, vec3(0.0));
    }

    vec3 dlogCinemaToLinear(vec3 x) {
        return mix((x - 0.0929) / 6.025,
                   (pow(vec3(10.0), 3.89616 * x - 2.27752) - 0.0108) / 0.9892,
                   step(vec3(0.14), x));
    }

    vec3 rec709Oetf(vec3 L) {
        L = max(L, vec3(0.0));
        return mix(4.5 * L, 1.099 * pow(L, vec3(0.45)) - 0.099, step(vec3(0.018), L));
    }

    vec3 gradeLinear(vec3 lin) {
        lin = max(lin, vec3(0.0)) * uExposure;
        float c = max(uContrast, 0.05);
        lin = pow(max(lin, vec3(1e-5)) / 0.18, vec3(c)) * 0.18;
        float y = dot(lin, vec3(0.2126, 0.7152, 0.0722));
        return mix(vec3(y), lin, uSat);
    }

    vec3 applyColor(vec3 rgb) {
        if (uLimited != 0) {
            rgb = clamp((rgb - vec3(16.0 / 255.0)) * (255.0 / 219.0), 0.0, 1.0);
        }
        vec3 outRgb = rgb;
        if (uColorMode == 0 || uColorMode == 5) {
            outRgb = rgb;
        } else if (uColorMode == 4) {
            outRgb = rec709Oetf(gradeLinear(dlogCinemaToLinear(rgb)));
        } else {
            vec3 lin = gradeLinear(dlogmToLinear(rgb));
            if (uColorMode == 1) outRgb = clamp(lin, 0.0, 1.0);
            else if (uColorMode == 2) outRgb = rec709Oetf(lin);
            else outRgb = pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.4));
        }
        if (abs(uGamma - 1.0) > 0.001) {
            outRgb = pow(max(outRgb, vec3(0.0)), vec3(max(uGamma, 0.05)));
        }
        return outRgb;
    }

    void main() {
        vec2 uv;
        if (uUnwrapFisheye != 0) {
            float lon = (vUv.x - 0.5) * uCentralH;
            float lat = mix(uLowerV, uUpperV, vUv.y);
            float cosLat = cos(lat);
            vec3 dir = normalize(vec3(cosLat * sin(lon), sin(lat), -cosLat * cos(lon)));
            float theta = acos(clamp(-dir.z, -1.0, 1.0));
            float phi = atan(dir.y, dir.x);
            const float halfFov = 1.701696021;  // kOsvFisheyeHalfFovRad (options.h)
            float r = theta / halfFov;
            if (r > 1.0) {
                outColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }
            uv = vec2(0.5) + 0.5 * r * vec2(cos(phi), sin(phi));
        } else {
            // SBS / mono ERP: compositor samples this image as equirect.
            uv = vUv * uUvScale + uUvOffset;
        }
        uv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
        outColor = vec4(clamp(applyColor(texture(videoTex, uv).rgb), 0.0, 1.0), 1.0);
    }
)_";

// Slow-mo temporal crossfade (SBS equirect blit path).
static const char* s_warpFragmentShader = R"_(
    #version 300 es
    precision highp float;
    in vec2 vUv;
    uniform sampler2D uPrev;
    uniform sampler2D uCurr;
    uniform float uT;
    layout(location = 0) out vec4 outColor;
    void main() {
        vec3 prev = texture(uPrev, vUv).rgb;
        vec3 curr = texture(uCurr, vUv).rgb;
        float t = clamp(uT, 0.0, 1.0);
        t = t * t * (3.0 - 2.0 * t);
        outColor = vec4(mix(prev, curr, t), 1.0);
    }
)_";

const GLfloat VERTICES_COORD[] = {
         // positions        //left textureCoords  //right textureCoords
         1.0f,  1.0f, 0.0f,    0.5f, 1.0f,       1.0f, 1.0f,  // top right  
         1.0f, -1.0f, 0.0f,    0.5f, 0.0f,       1.0f, 0.0f,  // bottom right 
        -1.0f, -1.0f, 0.0f,    0.0f, 0.0f,       0.5f, 0.0f,  // bottom left
        -1.0f,  1.0f, 0.0f,    0.0f, 1.0f,       0.5f, 1.0f   // top left
    };

const GLfloat VERTICES_COORD_OU[] = {  //over under
         // positions        //left textureCoords  //right textureCoords
         1.0f,  1.0f, 0.0f,    1.0f, 1.0f,       1.0f, 0.5f,  // top right  
         1.0f, -1.0f, 0.0f,    1.0f, 0.5f,       1.0f, 0.0f,  // bottom right 
        -1.0f, -1.0f, 0.0f,    0.0f, 0.5f,       0.0f, 0.0f,  // bottom left
        -1.0f,  1.0f, 0.0f,    0.0f, 1.0f,       0.0f, 0.5f   // top left
    };

const GLfloat VERTICES_COORD_2D[] = {
         // positions        // textureCoords
         1.0f,  1.0f, 0.0f,   1.0f, 1.0f,  // top right  
         1.0f, -1.0f, 0.0f,   1.0f, 0.0f,  // bottom right 
        -1.0f, -1.0f, 0.0f,   0.0f, 0.0f,  // bottom left
        -1.0f,  1.0f, 0.0f,   0.0f, 1.0f   // top left
    };

 const unsigned int s_indices[] = {
        0, 1, 3, // first triangle
        1, 2, 3  // second triangle
    };

XrPosef Identity() {
    XrPosef t{};
    t.orientation.w = 1;
    return t;
}

XrPosef Translation(const XrVector3f& translation) {
    XrPosef t = Identity();
    t.position = translation;
    return t;
}

// Slow-mo crossfade history scale for the SBS ERP blit path. 1.0 = 1:1 with the
// coded 8K frame (as sharp as 1x). That pass touches 354MB per redraw at 90Hz
// (~32GB/s), which is heavy for Pico 4's bus; drop to 0.5 there if slow-mo on 8K
// SBS starts dropping frames (it goes back to a 2x upsample, i.e. softer edges).
constexpr float kSbsInterpHistScale = 1.0f;

struct OpenGLESGraphicsPlugin : public IGraphicsPlugin {
    OpenGLESGraphicsPlugin(const std::shared_ptr<Options>& options, const std::shared_ptr<IPlatformPlugin> /*unused*/&) {
        m_options = options;
    };

    OpenGLESGraphicsPlugin(const OpenGLESGraphicsPlugin&) = delete;
    OpenGLESGraphicsPlugin& operator=(const OpenGLESGraphicsPlugin&) = delete;
    OpenGLESGraphicsPlugin(OpenGLESGraphicsPlugin&&) = delete;
    OpenGLESGraphicsPlugin& operator=(OpenGLESGraphicsPlugin&&) = delete;

    ~OpenGLESGraphicsPlugin() override {
        if (window.context.context) {
            ksGpuContext_SetCurrent(&window.context);
        }
        ReleaseVideoSurfaces();
        if (m_swapchainFramebuffer != 0) {
            glDeleteFramebuffers(1, &m_swapchainFramebuffer);
            m_swapchainFramebuffer = 0;
        }
        if (m_equirectProgram != 0) {
            glDeleteProgram(m_equirectProgram);
            m_equirectProgram = 0;
        }
        if (m_warpProgram != 0) {
            glDeleteProgram(m_warpProgram);
            m_warpProgram = 0;
        }
        if (m_oesCopyProgram != 0) {
            glDeleteProgram(m_oesCopyProgram);
            m_oesCopyProgram = 0;
        }
        if (m_histTex[0][0] != 0) {
            glDeleteTextures(4, &m_histTex[0][0]);
            memset(m_histTex, 0, sizeof(m_histTex));
        }
        if (m_equirectVao != 0) {
            glDeleteVertexArrays(1, &m_equirectVao);
            m_equirectVao = 0;
        }
        if (m_program != 0) {
            glDeleteProgram(m_program);
            m_program = 0;
        }
        if (m_uiProgram != 0) {
            glDeleteProgram(m_uiProgram);
            m_uiProgram = 0;
        }
        if (m_vao != 0) {
            glDeleteVertexArrays(1, &m_vao);
            m_vao = 0;
        }

        for (auto& colorToDepth : m_colorToDepthMap) {
            if (colorToDepth.second != 0) {
                glDeleteTextures(1, &colorToDepth.second);
            }
        }
        m_colorToDepthMap.clear();
        m_swapchainImageBuffers.clear();

        // The EGL context and surfaces from ksGpuWindow_Create belong to this
        // plugin instance. Leaving them alive keeps every texture the runtime
        // created on that context allocated — measured ~110MB per opened video
        // (2 eyes x 2100x2200 x 4B x 3 images), which grew GL memory to 3.8GB
        // after ~35 opens and froze the headset.
        // eglTerminate is deliberately skipped: the launcher's HWUI shares this
        // process-wide EGL display. The thread detach is required, though —
        // leaving a native thread attached aborts on exit.
        if (window.context.context != EGL_NO_CONTEXT) {
            ksGpuContext_Destroy(&window.context);
            ksGpuDevice_Destroy(&window.device);
            window.display = 0;
        }
        if (window.java.vm != nullptr) {
            window.java.vm->DetachCurrentThread();
            window.java.vm = nullptr;
        }
    }

    std::vector<std::string> GetInstanceExtensions() const override { return {XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME}; }

    ksGpuWindow window{};

    void DebugMessageCallback(GLenum source, GLenum type, GLuint id, GLenum severity, GLsizei length, const GLchar* message) {
        (void)source;
        (void)type;
        (void)id;
        // The Pico runtime emits a notification ("vr-marker,frame_end") on every single
        // frame; logging that at Info cost a string alloc + logd write per frame and
        // rotated the logcat ring buffer away within seconds, which hid the one-shot
        // view / eye-buffer diagnostics. Notifications go to Verbose (dropped by the
        // default Info threshold), real driver errors stay visible.
        Log::Level level = Log::Level::Verbose;
        if (severity == GL_DEBUG_SEVERITY_HIGH) {
            level = Log::Level::Error;
        } else if (severity == GL_DEBUG_SEVERITY_MEDIUM) {
            level = Log::Level::Warning;
        }
        Log::Write(level, "GLES Debug: " + std::string(message, 0, length));
    }

    void InitializeDevice(XrInstance instance, XrSystemId systemId) override {
        // Extension function must be loaded by name
        PFN_xrGetOpenGLESGraphicsRequirementsKHR pfnGetOpenGLESGraphicsRequirementsKHR = nullptr;
        CHECK_XRCMD(xrGetInstanceProcAddr(instance, "xrGetOpenGLESGraphicsRequirementsKHR",
                                          reinterpret_cast<PFN_xrVoidFunction*>(&pfnGetOpenGLESGraphicsRequirementsKHR)));

        XrGraphicsRequirementsOpenGLESKHR graphicsRequirements{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
        CHECK_XRCMD(pfnGetOpenGLESGraphicsRequirementsKHR(instance, systemId, &graphicsRequirements));

        // Initialize the gl extensions. Note we have to open a window.
        ksDriverInstance driverInstance{};
        ksGpuQueueInfo queueInfo{};
        ksGpuSurfaceColorFormat colorFormat{KS_GPU_SURFACE_COLOR_FORMAT_B8G8R8A8};
        ksGpuSurfaceDepthFormat depthFormat{KS_GPU_SURFACE_DEPTH_FORMAT_D24};
        ksGpuSampleCount sampleCount{KS_GPU_SAMPLE_COUNT_1};
        if (!ksGpuWindow_Create(&window, &driverInstance, &queueInfo, 0, colorFormat, depthFormat, sampleCount, 640, 480, false)) {
            THROW("Unable to create GL context");
        }

        GLint major = 0;
        GLint minor = 0;
        glGetIntegerv(GL_MAJOR_VERSION, &major);
        glGetIntegerv(GL_MINOR_VERSION, &minor);

        const XrVersion desiredApiVersion = XR_MAKE_VERSION(major, minor, 0);
        if (graphicsRequirements.minApiVersionSupported > desiredApiVersion) {
            THROW("Runtime does not support desired Graphics API and/or version");
        }

#if defined(XR_USE_PLATFORM_ANDROID)
        m_graphicsBinding.display = window.display;
        m_graphicsBinding.config = (EGLConfig)0;
        m_graphicsBinding.context = window.context.context;
#endif

        glEnable(GL_DEBUG_OUTPUT);
        glDebugMessageCallback(
            [](GLenum source, GLenum type, GLuint id, GLenum severity, GLsizei length, const GLchar* message,
               const void* userParam) {
                ((OpenGLESGraphicsPlugin*)userParam)->DebugMessageCallback(source, type, id, severity, length, message);
            },
            this);

        InitializeResources();
    }

    void InitializeResources() {
        glGenFramebuffers(1, &m_swapchainFramebuffer);

        //vertex shader
        GLuint vertexShader_v2 = glCreateShader(GL_VERTEX_SHADER);
        glShaderSource(vertexShader_v2, 1, &s_vertexShader, nullptr);
        glCompileShader(vertexShader_v2);
        CheckShader(vertexShader_v2);

        GLuint fragmentShader_v2 = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(fragmentShader_v2, 1, &s_fragmentShader, nullptr);
        glCompileShader(fragmentShader_v2);
        CheckShader(fragmentShader_v2);

        m_program = glCreateProgram();
        glAttachShader(m_program, vertexShader_v2);
        glAttachShader(m_program, fragmentShader_v2);
        glLinkProgram(m_program);
        CheckProgram(m_program);
        glUseProgram(m_program);

        glDeleteShader(vertexShader_v2);
        glDeleteShader(fragmentShader_v2);

        GLuint uiVert = glCreateShader(GL_VERTEX_SHADER);
        glShaderSource(uiVert, 1, &s_uiVertexShader, nullptr);
        glCompileShader(uiVert);
        CheckShader(uiVert);
        GLuint uiFrag = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(uiFrag, 1, &s_uiFragmentShader, nullptr);
        glCompileShader(uiFrag);
        CheckShader(uiFrag);
        m_uiProgram = glCreateProgram();
        glAttachShader(m_uiProgram, uiVert);
        glAttachShader(m_uiProgram, uiFrag);
        glLinkProgram(m_uiProgram);
        CheckProgram(m_uiProgram);
        m_uiColorLoc = glGetUniformLocation(m_uiProgram, "uColor");
        m_uiRectLoc = glGetUniformLocation(m_uiProgram, "uRect");
        m_uiRadiusLoc = glGetUniformLocation(m_uiProgram, "uRadius");
        m_uiAspectLoc = glGetUniformLocation(m_uiProgram, "uAspect");
        m_uiModeLoc = glGetUniformLocation(m_uiProgram, "uMode");
        m_uiTimeSecLoc = glGetUniformLocation(m_uiProgram, "uTimeSec");
        m_uiTimeFmtLoc = glGetUniformLocation(m_uiProgram, "uTimeFmt");
        m_uiTexLoc = glGetUniformLocation(m_uiProgram, "uUiTex");
        m_uiMVPLoc = glGetUniformLocation(m_uiProgram, "uMVP");
        glDeleteShader(uiVert);
        glDeleteShader(uiFrag);

        m_apos = (GLuint) glGetAttribLocation(m_program, "aPosition");
        m_atex = (GLuint) glGetAttribLocation(m_program, "aTexCoord");
        m_videoTexLocation = glGetUniformLocation(m_program, "videoTex");
        m_texMatrixLocation = glGetUniformLocation(m_program, "uTexMatrix");
        m_fisheyeLocation = glGetUniformLocation(m_program, "uFisheye");
        m_fisheyeHalfFovLocation = glGetUniformLocation(m_program, "uFisheyeHalfFov");
        m_stillTexLoc = glGetUniformLocation(m_program, "uStillTex");
        m_useStillLoc = glGetUniformLocation(m_program, "uUseStill");
        m_interpPrevLoc = glGetUniformLocation(m_program, "uInterpPrev");
        m_interpCurrLoc = glGetUniformLocation(m_program, "uInterpCurr");
        m_useInterpLoc = glGetUniformLocation(m_program, "uUseInterp");
        m_interpTLoc = glGetUniformLocation(m_program, "uInterpT");
        m_uvScaleLocation = glGetUniformLocation(m_program, "uUvScale");
        m_uvOffsetLocation = glGetUniformLocation(m_program, "uUvOffset");
        m_stabMatLoc = glGetUniformLocation(m_program, "uStab");
        m_stabPrevMatLoc = glGetUniformLocation(m_program, "uStabPrev");
        m_stabOnLoc = glGetUniformLocation(m_program, "uStabOn");
        m_colorModeLocation = glGetUniformLocation(m_program, "uColorMode");
        m_limitedLocation = glGetUniformLocation(m_program, "uLimited");
        m_exposureLocation = glGetUniformLocation(m_program, "uExposure");
        m_contrastLocation = glGetUniformLocation(m_program, "uContrast");
        m_gammaLocation = glGetUniformLocation(m_program, "uGamma");
        m_satLocation = glGetUniformLocation(m_program, "uSat");
        m_modelViewProjectionUniformLocation = glGetUniformLocation(m_program, "ModelViewProjection");
        glUniform1i(m_useInterpLoc, 0);

        // Equirect unwrap program (compositor layer path for 190-FISHEYE).
        GLuint eqVert = glCreateShader(GL_VERTEX_SHADER);
        glShaderSource(eqVert, 1, &s_equirectVertexShader, nullptr);
        glCompileShader(eqVert);
        CheckShader(eqVert);
        GLuint eqFrag = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(eqFrag, 1, &s_equirectFragmentShader, nullptr);
        glCompileShader(eqFrag);
        CheckShader(eqFrag);
        m_equirectProgram = glCreateProgram();
        glAttachShader(m_equirectProgram, eqVert);
        glAttachShader(m_equirectProgram, eqFrag);
        glLinkProgram(m_equirectProgram);
        CheckProgram(m_equirectProgram);
        glDeleteShader(eqFrag);
        m_eqVideoTexLoc = glGetUniformLocation(m_equirectProgram, "videoTex");
        m_eqTexMatrixLoc = glGetUniformLocation(m_equirectProgram, "uTexMatrix");
        m_eqColorModeLoc = glGetUniformLocation(m_equirectProgram, "uColorMode");
        m_eqLimitedLoc = glGetUniformLocation(m_equirectProgram, "uLimited");
        m_eqExposureLoc = glGetUniformLocation(m_equirectProgram, "uExposure");
        m_eqContrastLoc = glGetUniformLocation(m_equirectProgram, "uContrast");
        m_eqGammaLoc = glGetUniformLocation(m_equirectProgram, "uGamma");
        m_eqSatLoc = glGetUniformLocation(m_equirectProgram, "uSat");
        m_eqCentralHLoc = glGetUniformLocation(m_equirectProgram, "uCentralH");
        m_eqUpperVLoc = glGetUniformLocation(m_equirectProgram, "uUpperV");
        m_eqLowerVLoc = glGetUniformLocation(m_equirectProgram, "uLowerV");
        m_eqUnwrapLoc = glGetUniformLocation(m_equirectProgram, "uUnwrapFisheye");
        m_eqUvScaleLoc = glGetUniformLocation(m_equirectProgram, "uUvScale");
        m_eqUvOffsetLoc = glGetUniformLocation(m_equirectProgram, "uUvOffset");

        GLuint warpVert = glCreateShader(GL_VERTEX_SHADER);
        glShaderSource(warpVert, 1, &s_equirectVertexShader, nullptr);
        glCompileShader(warpVert);
        CheckShader(warpVert);
        GLuint warpFrag = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(warpFrag, 1, &s_warpFragmentShader, nullptr);
        glCompileShader(warpFrag);
        CheckShader(warpFrag);
        m_warpProgram = glCreateProgram();
        glAttachShader(m_warpProgram, warpVert);
        glAttachShader(m_warpProgram, warpFrag);
        glLinkProgram(m_warpProgram);
        CheckProgram(m_warpProgram);
        glDeleteShader(warpVert);
        glDeleteShader(warpFrag);
        m_warpPrevLoc = glGetUniformLocation(m_warpProgram, "uPrev");
        m_warpCurrLoc = glGetUniformLocation(m_warpProgram, "uCurr");
        m_warpTLoc = glGetUniformLocation(m_warpProgram, "uT");

        GLuint oesCopyFrag = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(oesCopyFrag, 1, &s_oesCopyFragmentShader, nullptr);
        glCompileShader(oesCopyFrag);
        CheckShader(oesCopyFrag);
        m_oesCopyProgram = glCreateProgram();
        glAttachShader(m_oesCopyProgram, eqVert);
        glAttachShader(m_oesCopyProgram, oesCopyFrag);
        glLinkProgram(m_oesCopyProgram);
        CheckProgram(m_oesCopyProgram);
        glDeleteShader(oesCopyFrag);
        m_oesCopyVideoLoc = glGetUniformLocation(m_oesCopyProgram, "videoTex");
        m_oesCopyMatrixLoc = glGetUniformLocation(m_oesCopyProgram, "uTexMatrix");

        glDeleteShader(eqVert);
        glGenVertexArrays(1, &m_equirectVao);

        glGenVertexArrays(1, &m_vao);
        glGenBuffers(1, &m_meshVbo);
        glGenBuffers(1, &m_meshEbo);
        glBindVertexArray(m_vao);
        glBindBuffer(GL_ARRAY_BUFFER, m_meshVbo);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, m_meshEbo);
        glEnableVertexAttribArray(m_apos);
        glEnableVertexAttribArray(m_atex);

        if (UsesCameraRec709Grade()) {
            // Rec.709 camera MP4 (incl. Q3U / flat): skip the D-Log grade used for Osmo .osv.
            m_colorMode = 0;
            m_contrast = 1.f;
            m_saturation = 1.f;
            m_exposure = 1.f;
            m_gamma = 1.f;
        }

        ApplyVideoModeGeometry(0, 0);

        glUniform1i(m_videoTexLocation, 0);
        const float identity[16] = {
            1, 0, 0, 0,
            0, 1, 0, 0,
            0, 0, 1, 0,
            0, 0, 0, 1
        };
        memcpy(m_texMatrix[0], identity, sizeof(identity));
        memcpy(m_texMatrix[1], identity, sizeof(identity));
    }

    JNIEnv* GetJniEnv() {
        if (!m_options || !m_options->Vm) return nullptr;
        JNIEnv* env = nullptr;
        if (m_options->Vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (m_options->Vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
                return nullptr;
            }
        }
        return env;
    }

    bool CreateVideoSurfaces(int width, int height) override {
        ksGpuContext_SetCurrent(&window.context);
        JNIEnv* env = GetJniEnv();
        if (!env) {
            Log::Write(Log::Level::Error, "CreateVideoSurfaces: no JNI env");
            return false;
        }

        // A previous session or a resume may still own a SurfaceTexture pair.
        // Creating a second set without dropping the first leaks a full-size
        // buffer queue (an 8K pair is ~100MB+) and can block the next MediaCodec
        // open, so always tear the old set down first (idempotent).
        ReleaseVideoSurfaces();

        glGenTextures(2, m_oesTex);
        GLfloat maxAniso = 1.0f;
        glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, &maxAniso);
        const GLfloat aniso = maxAniso > 1.0f ? maxAniso : 1.0f;
        for (int i = 0; i < 2; i++) {
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_oesTex[i]);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            if (aniso > 1.0f) {
                glTexParameterf(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAX_ANISOTROPY_EXT, aniso);
            }
        }
        Log::Write(Log::Level::Info, Fmt("OES anisotropy=%.1f", aniso));
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

        jclass stCls = env->FindClass("android/graphics/SurfaceTexture");
        jclass sfCls = env->FindClass("android/view/Surface");
        if (!stCls || !sfCls) {
            Log::Write(Log::Level::Error, "CreateVideoSurfaces: class not found");
            return false;
        }
        jmethodID stCtor = env->GetMethodID(stCls, "<init>", "(I)V");
        jmethodID setSize = env->GetMethodID(stCls, "setDefaultBufferSize", "(II)V");
        jmethodID sfCtor = env->GetMethodID(sfCls, "<init>", "(Landroid/graphics/SurfaceTexture;)V");
        m_stUpdate = env->GetMethodID(stCls, "updateTexImage", "()V");
        m_stGetMatrix = env->GetMethodID(stCls, "getTransformMatrix", "([F)V");
        m_stGetTs = env->GetMethodID(stCls, "getTimestamp", "()J");
        if (!stCtor || !setSize || !sfCtor || !m_stUpdate || !m_stGetMatrix) {
            Log::Write(Log::Level::Error, "CreateVideoSurfaces: method not found");
            return false;
        }

        jfloatArray localArr = env->NewFloatArray(16);
        m_texMatrixArr = (jfloatArray)env->NewGlobalRef(localArr);
        env->DeleteLocalRef(localArr);

        for (int i = 0; i < 2; i++) {
            jobject st = env->NewObject(stCls, stCtor, (jint)m_oesTex[i]);
            env->CallVoidMethod(st, setSize, width, height);
            jobject sf = env->NewObject(sfCls, sfCtor, st);
            m_stObj[i] = env->NewGlobalRef(st);
            m_sfObj[i] = env->NewGlobalRef(sf);
            m_videoWin[i] = ANativeWindow_fromSurface(env, m_sfObj[i]);
            env->DeleteLocalRef(st);
            env->DeleteLocalRef(sf);
            Log::Write(Log::Level::Info, Fmt("video surface eye=%d tex=%u win=%p %dx%d", i, m_oesTex[i], m_videoWin[i],
                                             width, height));
        }
        m_videoReady = m_videoWin[0] && m_videoWin[1];
        m_sync.queued[0] = 0;
        m_sync.queued[1] = 0;
        m_sync.drain = false;
        m_sync.inStereoRender = false;
        return m_videoReady;
    }

    ANativeWindow* GetVideoWindow(int eye) override {
        if (eye < 0 || eye > 1) return nullptr;
        return m_videoWin[eye];
    }

    VideoSurfaceSync* GetVideoSync() override { return &m_sync; }

    void DrainSurfacesIfNeeded(JNIEnv* env) {
        (void)env;
        // Dual-track: do not updateTexImage both OES here — Adreno can invalidate
        // the first eye. Per-eye update stays in RenderView.
        // Single-plane (SBS / Q3U TB): latch once in UpdateVideoTextures before either eye.
        m_sync.drain = false;
    }

    bool IsSinglePlaneVideoMode() const {
        return m_options && (m_options->VideoMode == "SBS-ERP-VR180"
                             || m_options->VideoMode == "200-FISHEYE-TB"
                             || m_options->VideoMode == "2D");
    }

    void UpdateOneEyeTexture(int eye, JNIEnv* env, bool needTimestamp = true) {
        if (eye < 0 || eye > 1 || !m_stObj[eye] || !m_stUpdate) return;
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_oesTex[eye]);
        env->CallVoidMethod(m_stObj[eye], m_stUpdate);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(m_stObj[eye], m_stGetMatrix, m_texMatrixArr);
        env->GetFloatArrayRegion(m_texMatrixArr, 0, 16, m_texMatrix[eye]);
        // Timestamp is only read by the equirect-redraw check and slow-mo history;
        // a plain fisheye 1x frame skips the JNI call.
        if (needTimestamp && m_stGetTs) {
            m_videoTsNs[eye] = env->CallLongMethod(m_stObj[eye], m_stGetTs);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
    }

    bool IsFisheyeVideoMode() const {
        return m_options && (m_options->VideoMode == "190-FISHEYE"
                             || m_options->VideoMode == "200-FISHEYE-TB");
    }

    /**
     * 0=off, 1=crossfade. Java setting. Querying it every frame cost three JNI
     * round trips, so cache the method id and poll at most twice a second — plus
     * immediately when the slow-mo button changes state.
     */
    void RefreshSlowMoFiMode() {
        if (!m_options || !m_options->Activity) return;
        const bool slowNow = m_player && m_player->isSlowMotion();
        const int64_t nowNs = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                      std::chrono::steady_clock::now().time_since_epoch())
                                      .count();
        if (m_getSlowMoFiMid && slowNow == m_slowMoFiSlow && nowNs - m_slowMoFiRefreshNs < 500000000LL) {
            return;
        }
        m_slowMoFiRefreshNs = nowNs;
        m_slowMoFiSlow = slowNow;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        if (!m_getSlowMoFiMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return;
            m_getSlowMoFiMid = env->GetMethodID(cls, "getSlowMoFiAlgorithm", "()I");
            env->DeleteLocalRef(cls);
            if (!m_getSlowMoFiMid) return;
        }
        jint code = env->CallIntMethod(m_options->Activity, m_getSlowMoFiMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        if (code < 0) code = 0;
        if (code > 1) code = 1;
        m_slowMoFiMode = (int)code;
    }

    bool SlowMoInterpActive() const {
        return m_player && m_player->isSlowMotion() && !m_photoMode && !m_stillReady
               && m_slowMoFiMode != 0;
    }

    /**
     * After frame B arrives, blend A→B over the next interval whose length is
     * (arriveB - arriveA). t=0 right when B lands (show A→B), t=1 when the next
     * frame is due. Using (now-arriveA)/(arriveB-arriveA) would stick at ~1.
     */
    float FrameInterpT(int eye = 0) const {
        if (eye < 0 || eye > 1) eye = 0;
        if (m_histCount[eye] < 2) return 1.f;
        const int curr = m_histSlot[eye];
        const int prev = 1 - curr;
        const int64_t arrivePrev = m_histArriveNs[eye][prev];
        const int64_t arriveCurr = m_histArriveNs[eye][curr];
        const int64_t span = arriveCurr - arrivePrev;
        if (span <= 1000000LL) return 1.f;
        struct timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        const int64_t nowNs = (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec + 4000000LL;
        double t = (double)(nowNs - arriveCurr) / (double)span;
        if (t < 0.0) t = 0.0;
        if (t > 1.0) t = 1.0;
        return (float)t;
    }

    bool VideoEquirectNeedsRedraw() const override {
        if (m_videoTsNs[0] != m_equirectBlitTs || m_gradeSerial != m_equirectBlitGrade) return true;
        // Slow-mo SBS: keep redrawing so intermediate blends show between decoded frames.
        if (SlowMoInterpActive() && m_options && m_options->VideoMode == "SBS-ERP-VR180"
            && m_histCount[0] >= 2) {
            return true;
        }
        return false;
    }

    void MarkVideoEquirectRedrawn() override {
        m_equirectBlitTs = m_videoTsNs[0];
        m_equirectBlitGrade = m_gradeSerial;
        m_lastSubmittedT = FrameInterpT();
    }

    void UpdateVideoTextures() override {
        RefreshSlowMoFiMode();
        JNIEnv* env = GetJniEnv();
        if (env) DrainSurfacesIfNeeded(env);
        m_sync.inStereoRender = true;
        m_singlePlaneTexLatched = false;
        // Q3U TB / SBS share one SurfaceTexture. Latch before either eye draws so
        // both sample the same completed buffer (avoids mid-upload L/R tearing on
        // tall 3840x7680 frames when updateTexImage ran only during left-eye pass).
        if (IsSinglePlaneVideoMode() && m_videoReady && env) {
            // Same GL context as the eye draws, so the latch is ordered without a flush.
            UpdateOneEyeTexture(0, env);
            m_singlePlaneTexLatched = true;
        }
        const int64_t nowNs = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                  std::chrono::steady_clock::now().time_since_epoch())
                                  .count();
        if (m_vtLogNs == 0) m_vtLogNs = nowNs;
        if (++m_vtFrames >= 30 && nowNs - m_vtLogNs >= 1000000000LL) {
            const double sec = (double)(nowNs - m_vtLogNs) / 1e9;
            Log::Write(Log::Level::Info,
                       Fmt("render video-texture fps=%.1f singlePlane=%d", (double)m_vtFrames / sec,
                           m_singlePlaneTexLatched ? 1 : 0));
            m_vtFrames = 0;
            m_vtLogNs = nowNs;
        }
    }

    void EndVideoFrame() override {
        m_sync.inStereoRender = false;
        m_singlePlaneTexLatched = false;
    }

    void ReleaseVideoSurfaces() override {
        // Must release Surface/SurfaceTexture explicitly — DeleteGlobalRef alone
        // leaves buffer queues alive and blocks the next MediaCodec open on Quest.
        if (window.context.context) {
            ksGpuContext_SetCurrent(&window.context);
        }
        JNIEnv* env = GetJniEnv();
        jmethodID sfRelease = nullptr;
        jmethodID stRelease = nullptr;
        if (env) {
            jclass sfCls = env->FindClass("android/view/Surface");
            jclass stCls = env->FindClass("android/graphics/SurfaceTexture");
            if (sfCls) sfRelease = env->GetMethodID(sfCls, "release", "()V");
            if (stCls) stRelease = env->GetMethodID(stCls, "release", "()V");
            if (sfCls) env->DeleteLocalRef(sfCls);
            if (stCls) env->DeleteLocalRef(stCls);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        for (int i = 0; i < 2; i++) {
            if (m_videoWin[i]) {
                ANativeWindow_release(m_videoWin[i]);
                m_videoWin[i] = nullptr;
            }
            if (env) {
                if (m_sfObj[i]) {
                    if (sfRelease) {
                        env->CallVoidMethod(m_sfObj[i], sfRelease);
                        if (env->ExceptionCheck()) env->ExceptionClear();
                    }
                    env->DeleteGlobalRef(m_sfObj[i]);
                    m_sfObj[i] = nullptr;
                }
                if (m_stObj[i]) {
                    if (stRelease) {
                        env->CallVoidMethod(m_stObj[i], stRelease);
                        if (env->ExceptionCheck()) env->ExceptionClear();
                    }
                    env->DeleteGlobalRef(m_stObj[i]);
                    m_stObj[i] = nullptr;
                }
            }
        }
        if (env && m_texMatrixArr) {
            env->DeleteGlobalRef(m_texMatrixArr);
            m_texMatrixArr = nullptr;
        }
        if (m_oesTex[0] || m_oesTex[1]) {
            glDeleteTextures(2, m_oesTex);
            m_oesTex[0] = m_oesTex[1] = 0;
        }
        m_stUpdate = nullptr;
        m_stGetMatrix = nullptr;
        m_stGetTs = nullptr;
        m_videoReady = false;
        m_singlePlaneTexLatched = false;
        m_sync.queued[0] = 0;
        m_sync.queued[1] = 0;
        m_sync.drain = false;
        m_sync.inStereoRender = false;
        ResetInterpHistory();
    }

    void CheckShader(GLuint shader) {
        GLint r = 0;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &r);
        if (r == GL_FALSE) {
            GLchar msg[4096] = {};
            GLsizei length;
            glGetShaderInfoLog(shader, sizeof(msg), &length, msg);
            THROW(Fmt("Compile shader failed: %s", msg));
        }
    }

    void CheckProgram(GLuint prog) {
        GLint r = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &r);
        if (r == GL_FALSE) {
            GLchar msg[4096] = {};
            GLsizei length;
            glGetProgramInfoLog(prog, sizeof(msg), &length, msg);
            THROW(Fmt("Link program failed: %s", msg));
        }
    }

    int64_t SelectColorSwapchainFormat(const std::vector<int64_t>& runtimeFormats) const override {
        // Prefer a display-referred (sRGB) buffer on every runtime: the compositor then
        // decodes exactly what the shader encodes, so Rec.709 camera footage needs no
        // extra grade and the D-Log path can write the Rec.709 OETF. Pico 4 exposes
        // sRGB layers too (its own compositor layers use GL_SRGB8_ALPHA8); RGBA8 remains
        // the fallback for runtimes that only offer linear buffers.
        constexpr int64_t SupportedColorSwapchainFormats[] = {
            GL_SRGB8_ALPHA8,
            GL_RGBA8,
            GL_RGBA8_SNORM,
        };

        auto swapchainFormatIt =
            std::find_first_of(runtimeFormats.begin(), runtimeFormats.end(), std::begin(SupportedColorSwapchainFormats),
                               std::end(SupportedColorSwapchainFormats));
        if (swapchainFormatIt == runtimeFormats.end()) {
            THROW("No runtime swapchain format supported for color swapchain");
        }

        Log::Write(Log::Level::Info, Fmt("Selected color swapchain format=0x%llx", (long long)*swapchainFormatIt));
        return *swapchainFormatIt;
    }

    /** Camera Rec.709 MP4 (SBS ERP / Q3U TB / flat 2D): no D-Log grade. */
    bool UsesCameraRec709Grade() const {
        return m_options && (m_options->VideoMode == "SBS-ERP-VR180" ||
                             m_options->VideoMode == "200-FISHEYE-TB" ||
                             m_options->VideoMode == "2D");
    }

    void ConfigureColorPipeline(int64_t colorSwapchainFormat, bool colorSpaceExtension) override {
        m_displayReferredBuffer =
            (colorSwapchainFormat == GL_SRGB8_ALPHA8 || colorSwapchainFormat == GL_SRGB8);
        // Modes printing the camera's own Rec.709 signal (mode 0) stay as set at init:
        // pass-through is correct once the buffer is display-referred.
        if (UsesCameraRec709Grade()) {
            Log::Write(Log::Level::Info,
                       Fmt("color pipeline: format=0x%llx sRGB=%d colorSpaceExt=%d mode=0 (camera Rec.709)",
                           (long long)colorSwapchainFormat, m_displayReferredBuffer ? 1 : 0,
                           colorSpaceExtension ? 1 : 0));
            return;
        }
        if (m_displayReferredBuffer) {
            // The compositor decodes sRGB, so write display-encoded Rec.709 from D-Log.
            m_colorMode = 2;
            m_contrast = 1.05f;
            m_saturation = 1.02f;
        } else {
            // Linear buffer (no sRGB layer): keep linear light, as XR_FB_color_space Rec.709 expects.
            m_colorMode = 1;
            m_contrast = 1.15f;
            m_saturation = 1.08f;
        }
        Log::Write(Log::Level::Info,
                   Fmt("color pipeline: format=0x%llx sRGB=%d colorSpaceExt=%d mode=%d", (long long)colorSwapchainFormat,
                       m_displayReferredBuffer ? 1 : 0, colorSpaceExtension ? 1 : 0, m_colorMode));
    }

    void PrepareSwapchainFramebuffer(int64_t swapchainFormat) {
        // sRGB path: store display-encoded values without GL converting them again.
#ifndef GL_FRAMEBUFFER_SRGB
#define GL_FRAMEBUFFER_SRGB 0x8DB9
#endif
        if (swapchainFormat == GL_SRGB8_ALPHA8 || swapchainFormat == GL_SRGB8) {
            glDisable(GL_FRAMEBUFFER_SRGB);
        }
    }

    const XrBaseInStructure* GetGraphicsBinding() const override {
        return reinterpret_cast<const XrBaseInStructure*>(&m_graphicsBinding);
    }

    std::vector<XrSwapchainImageBaseHeader*> AllocateSwapchainImageStructs(
        uint32_t capacity, const XrSwapchainCreateInfo& /*swapchainCreateInfo*/) override {
        // Allocate and initialize the buffer of image structs (must be sequential in memory for xrEnumerateSwapchainImages).
        // Return back an array of pointers to each swapchain image struct so the consumer doesn't need to know the type/size.
        std::vector<XrSwapchainImageOpenGLESKHR> swapchainImageBuffer(capacity);
        std::vector<XrSwapchainImageBaseHeader*> swapchainImageBase;
        for (XrSwapchainImageOpenGLESKHR& image : swapchainImageBuffer) {
            image.type = XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR;
            swapchainImageBase.push_back(reinterpret_cast<XrSwapchainImageBaseHeader*>(&image));
        }

        // Keep the buffer alive by moving it into the list of buffers.
        m_swapchainImageBuffers.push_back(std::move(swapchainImageBuffer));

        return swapchainImageBase;
    }

    uint32_t GetDepthTexture(uint32_t colorTexture) {
        // If a depth-stencil view has already been created for this back-buffer, use it.
        auto depthBufferIt = m_colorToDepthMap.find(colorTexture);
        if (depthBufferIt != m_colorToDepthMap.end()) {
            return depthBufferIt->second;
        }

        // This back-buffer has no corresponding depth-stencil texture, so create one with matching dimensions.

        GLint width;
        GLint height;
        glBindTexture(GL_TEXTURE_2D, colorTexture);
        glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH, &width);
        glGetTexLevelParameteriv(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT, &height);

        uint32_t depthTexture;
        glGenTextures(1, &depthTexture);
        glBindTexture(GL_TEXTURE_2D, depthTexture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT24, width, height, 0, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, nullptr);

        m_colorToDepthMap.insert(std::make_pair(colorTexture, depthTexture));

        return depthTexture;
    }

    void RenderView(const XrCompositionLayerProjectionView& layerView, const XrSwapchainImageBaseHeader* swapchainImage,
                    int64_t swapchainFormat, const std::vector<Cube>& cubes) override {
    }

    void RenderView(const XrCompositionLayerProjectionView& layerView, const XrSwapchainImageBaseHeader* swapchainImage,
                    int64_t swapchainFormat, const std::shared_ptr<MediaFrame>& frame, const int32_t eye) override {
        CHECK(layerView.subImage.imageArrayIndex == 0);  // Texture arrays not supported.

        glBindFramebuffer(GL_FRAMEBUFFER, m_swapchainFramebuffer);
        PrepareSwapchainFramebuffer(swapchainFormat);

        const uint32_t colorTexture = reinterpret_cast<const XrSwapchainImageOpenGLESKHR*>(swapchainImage)->image;

        glViewport(static_cast<GLint>(layerView.subImage.imageRect.offset.x),
                   static_cast<GLint>(layerView.subImage.imageRect.offset.y),
                   static_cast<GLsizei>(layerView.subImage.imageRect.extent.width),
                   static_cast<GLsizei>(layerView.subImage.imageRect.extent.height));

        glDisable(GL_BLEND);
        glFrontFace(GL_CW);
        glCullFace(GL_BACK);
        // Flat 2D uses the same CW winding as 3D-SBS; Quest view matrix treats that as
        // a back face, so keep cull off for 2D or the panel is invisible.
        if (m_options->VideoMode == "190-FISHEYE" || m_options->VideoMode == "200-FISHEYE-TB"
            || m_options->VideoMode == "SBS-ERP-VR180" || m_options->VideoMode == "2D") {
            glDisable(GL_CULL_FACE);
        } else {
            glEnable(GL_CULL_FACE);
        }
        // Hemisphere / panel is a single surface. Skip depth so the eye buffer
        // does not store a full-resolution depth image every frame.
        glDisable(GL_DEPTH_TEST);

        const uint32_t depthTexture = GetDepthTexture(colorTexture);

        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTexture, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depthTexture, 0);

        glClearColor(DarkSlateGray[0], DarkSlateGray[1], DarkSlateGray[2], DarkSlateGray[3]);
        glClear(GL_COLOR_BUFFER_BIT);

        glUseProgram(m_program);
        glBindVertexArray(m_vao);

        const auto& pose = layerView.pose;
        XrMatrix4x4f proj;
        XrMatrix4x4f_CreateProjectionFov(&proj, GRAPHICS_OPENGL_ES, layerView.fov, 0.05f, 100.0f);
        XrMatrix4x4f toView;
        XrVector3f scale{1.f, 1.f, 1.f};
        XrMatrix4x4f_CreateTranslationRotationScale(&toView, &pose.position, &pose.orientation, &scale);
        XrMatrix4x4f view;
        XrMatrix4x4f_InvertRigidBody(&view, &toView);
        XrMatrix4x4f vp;
        XrMatrix4x4f_Multiply(&vp, &proj, &view);

        //modify screen position
        if (m_options->VideoMode != "190-FISHEYE" && m_options->VideoMode != "200-FISHEYE-TB"
            && m_options->VideoMode != "360" && m_options->VideoMode != "SBS-ERP-VR180") {
            m_pose.position.z = m_disdance;
        }

        XrMatrix4x4f model;
        XrMatrix4x4f mvp;
        XrMatrix4x4f_CreateTranslationRotationScale(&model, &m_pose.position, &m_pose.orientation, &m_scale);
        XrMatrix4x4f_Multiply(&mvp, &vp, &model);

        DrainStillUpload();
        if (m_oesTex[0] != 0 || m_stillReady) {
            if (m_options->VideoMode == "3D-SBS" || m_options->VideoMode == "3D-OU") {
                GLuint aTexCoord = (GLuint) glGetAttribLocation(m_program, "aTexCoord");
                int32_t offset = 3 + (eye * 2);
                glVertexAttribPointer(aTexCoord, 2, GL_FLOAT, GL_FALSE, 7 * sizeof(float), (void*)(offset * sizeof(float)));
                glEnableVertexAttribArray(aTexCoord);
            }

            EnsureSwapEyesLoaded();
            const bool sbsErp = m_options->VideoMode == "SBS-ERP-VR180";
            const bool tbFish = m_options->VideoMode == "200-FISHEYE-TB";
            const bool flat2d = m_options->VideoMode == "2D";
            const bool singlePlane = sbsErp || tbFish || flat2d;
            // Dual-track .osv: each eye has its own OES; SBS/TB share one plane.
            int contentEye = eye;
            if (m_swapEyes && !singlePlane && m_oesTex[0] != 0 && m_oesTex[1] != 0) {
                contentEye = eye == 0 ? 1 : 0;
            }
            const int eyeIndex = singlePlane ? 0 : ((contentEye == 1 && m_oesTex[1] != 0) ? 1 : 0);
            if (m_videoReady) {
                if (singlePlane) {
                    // Already latched in UpdateVideoTextures — never update between eyes.
                    if (!m_singlePlaneTexLatched) {
                        JNIEnv* env = GetJniEnv();
                        if (env) {
                            UpdateOneEyeTexture(0, env);
                            m_singlePlaneTexLatched = true;
                        }
                    }
                } else {
                    JNIEnv* env = GetJniEnv();
                    if (env) {
                        // Only slow-mo history needs SurfaceTexture timestamps here.
                        UpdateOneEyeTexture(eyeIndex, env, SlowMoInterpActive());
                    }
                }
            }

            // Slow-mo temporal blend for OSV (kOsvFisheyeFovDeg) and QooCam TB (200°).
            const bool fisheye = m_options->VideoMode == "190-FISHEYE" || tbFish;
            const bool wantProjInterp = fisheye && SlowMoInterpActive() && m_oesCopyProgram;
            if (m_interpWasOn && !wantProjInterp) ResetInterpHistory();
            m_interpWasOn = wantProjInterp;
            if (wantProjInterp) {
                EnsureInterpTargets(FisheyeInterpHistW(tbFish), FisheyeInterpHistH(tbFish));
                CaptureOesPlane(eyeIndex, eyeIndex);
                // Restore eye-buffer FBO / viewport after hist blit.
                glBindFramebuffer(GL_FRAMEBUFFER, m_swapchainFramebuffer);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTexture, 0);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depthTexture, 0);
                glViewport(static_cast<GLint>(layerView.subImage.imageRect.offset.x),
                           static_cast<GLint>(layerView.subImage.imageRect.offset.y),
                           static_cast<GLsizei>(layerView.subImage.imageRect.extent.width),
                           static_cast<GLsizei>(layerView.subImage.imageRect.extent.height));
                glUseProgram(m_program);
                glBindVertexArray(m_vao);
            }

            const int histEye = eyeIndex;
            const bool useProjInterp =
                    wantProjInterp && m_histCount[histEye] >= 1 && m_histTex[histEye][0] != 0;
            const int currSlot = m_histSlot[histEye];
            const int prevSlot = (m_histCount[histEye] >= 2) ? (1 - currSlot) : currSlot;
            const float interpT = useProjInterp ? FrameInterpT(histEye) : 1.f;

            glActiveTexture(GL_TEXTURE0);
            if (m_oesTex[eyeIndex] != 0) {
                glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_oesTex[eyeIndex]);
            }
            glUniform1i(m_videoTexLocation, 0);
            glUniform1i(m_fisheyeLocation, fisheye ? 1 : 0);
            // Source lens FOV, full angle across the circle (options.h)
            glUniform1f(m_fisheyeHalfFovLocation, tbFish ? kQ3uFisheyeHalfFovRad : kOsvFisheyeHalfFovRad);
            if (m_stabOnLoc >= 0) {
                float stabCurr[16];
                float stabPrev[16];
                bool stabOn = false;
                bool stabPrevOn = false;
                if (fisheye && m_player && StabEnabled()) {
                    const int64_t shown = m_player->getPositionUs();
                    const int64_t queued = m_player->getSeekTargetUs();
                    const int64_t prefetch = m_pendingSeekTargetUs >= 0 ? m_pendingSeekTargetUs
                                             : (queued >= 0 ? queued : shown);
                    OsvStabNoteTiming(prefetch, m_player->getDurationUs());
                    int64_t currUs = shown;
                    int64_t prevUs = shown;
                    if (useProjInterp && m_histCount[histEye] >= 1) {
                        const int64_t hu = m_histMediaUs[histEye][currSlot];
                        if (hu >= 0) currUs = hu;
                        if (m_histCount[histEye] >= 2) {
                            const int64_t pu = m_histMediaUs[histEye][prevSlot];
                            if (pu >= 0) prevUs = pu;
                        }
                    }
                    stabOn = OsvStabMatrix(currUs, stabCurr);
                    if (useProjInterp && m_histCount[histEye] >= 2 && prevUs != currUs) {
                        stabPrevOn = OsvStabMatrix(prevUs, stabPrev);
                    }
                    if (stabOn && !stabPrevOn) {
                        std::memcpy(stabPrev, stabCurr, sizeof(stabCurr));
                        stabPrevOn = true;
                    }
                }
                glUniform1i(m_stabOnLoc, stabOn ? 1 : 0);
                if (stabOn) {
                    if (m_stabMatLoc >= 0) glUniformMatrix4fv(m_stabMatLoc, 1, GL_FALSE, stabCurr);
                    if (m_stabPrevMatLoc >= 0) {
                        glUniformMatrix4fv(m_stabPrevMatLoc, 1, GL_FALSE,
                                           stabPrevOn ? stabPrev : stabCurr);
                    }
                }
            }
            if (m_stillTex == 0) {
                glGenTextures(1, &m_stillTex);
                glBindTexture(GL_TEXTURE_2D, m_stillTex);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                const uint8_t black[4] = {0, 0, 0, 255};
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, black);
            }
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, m_stillTex);
            glUniform1i(m_stillTexLoc, 1);
            glUniform1i(m_useStillLoc, m_stillReady ? 1 : 0);
            // Adreno samples all declared samplers — always bind units 2/3.
            // Prev+curr from hist at the same size (see fragment mix).
            const GLuint interpPrevTex =
                    useProjInterp ? m_histTex[histEye][prevSlot] : m_stillTex;
            const GLuint interpCurrTex =
                    useProjInterp ? m_histTex[histEye][currSlot] : m_stillTex;
            glActiveTexture(GL_TEXTURE2);
            glBindTexture(GL_TEXTURE_2D, interpPrevTex);
            glUniform1i(m_interpPrevLoc, 2);
            glActiveTexture(GL_TEXTURE3);
            glBindTexture(GL_TEXTURE_2D, interpCurrTex);
            glUniform1i(m_interpCurrLoc, 3);
            glUniform1i(m_useInterpLoc, useProjInterp ? 1 : 0);
            glUniform1f(m_interpTLoc, useProjInterp ? interpT : 1.f);
            if (sbsErp) {
                const bool leftHalf = m_swapEyes ? (eye != 0) : (eye == 0);
                glUniform2f(m_uvScaleLocation, 0.5f, 1.f);
                glUniform2f(m_uvOffsetLocation, leftHalf ? 0.f : 0.5f, 0.f);
            } else if (tbFish) {
                // Top-bottom: top square → left eye (v=0.5..1 in GL), bottom → right.
                const bool topHalf = m_swapEyes ? (eye != 0) : (eye == 0);
                glUniform2f(m_uvScaleLocation, 1.f, 0.5f);
                glUniform2f(m_uvOffsetLocation, 0.f, topHalf ? 0.5f : 0.f);
            } else {
                glUniform2f(m_uvScaleLocation, 1.f, 1.f);
                glUniform2f(m_uvOffsetLocation, 0.f, 0.f);
            }
            glUniform1i(m_colorModeLocation, m_colorMode);
            glUniform1i(m_limitedLocation, m_limitedExpand ? 1 : 0);
            glUniform1f(m_exposureLocation, m_exposure);
            glUniform1f(m_contrastLocation, m_contrast);
            glUniform1f(m_gammaLocation, m_gamma);
            glUniform1f(m_satLocation, m_saturation);
            glUniformMatrix4fv(m_texMatrixLocation, 1, GL_FALSE, m_texMatrix[eyeIndex]);
            glUniformMatrix4fv(m_modelViewProjectionUniformLocation, 1, GL_FALSE, reinterpret_cast<const GLfloat*>(&mvp));

            if (m_options->VideoMode == "3D-SBS" || m_options->VideoMode == "3D-OU" || m_options->VideoMode == "2D") {
                glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_INT, 0);
            } else if (m_options->VideoMode == "360" || m_options->VideoMode == "190-FISHEYE"
                       || m_options->VideoMode == "200-FISHEYE-TB"
                       || m_options->VideoMode == "SBS-ERP-VR180") {
                glDrawElements(GL_TRIANGLES, m_indices.size(), GL_UNSIGNED_INT, 0);
            }
            // Video is on screen and the FBO/viewport are still ours: diagnostic dump point.
            // Let the decoder/SurfaceTexture pipeline settle first (a seek or a loop right
            // after start still holds a partially updated frame).
            if (m_videoReady && ++m_dumpSettleFrames >= 240) {
                MaybeDumpEyeBuffer((int)layerView.subImage.imageRect.extent.width,
                                   (int)layerView.subImage.imageRect.extent.height, (int)eye);
            }
        }

        if (m_showModePatch) {
            static const float kModeColor[][3] = {
                {1.f, 0.15f, 0.15f},
                {0.15f, 1.f, 0.2f},
                {0.2f, 0.4f, 1.f},
                {1.f, 0.9f, 0.15f},
                {1.f, 0.2f, 1.f},
                {1.f, 1.f, 1.f},
            };
            const int mode = std::max(0, std::min(m_colorMode, 5));
            const int bar = std::max(32, layerView.subImage.imageRect.extent.width / 28);
            glEnable(GL_SCISSOR_TEST);
            glScissor(layerView.subImage.imageRect.offset.x, layerView.subImage.imageRect.offset.y, bar, bar);
            glClearColor(kModeColor[mode][0], kModeColor[mode][1], kModeColor[mode][2], 1.f);
            glClear(GL_COLOR_BUFFER_BIT);
            glDisable(GL_SCISSOR_TEST);
        }

        DrawPlaybackHud(layerView, vp);
        DrawScrubHint(layerView, vp);
        DrawBufferSpeedOverlay(layerView, vp);
        DrawRays(layerView, vp);

        glBindVertexArray(0);
        glUseProgram(0);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }

    bool IsSwapEyes() override {
        EnsureSwapEyesLoaded();
        return m_swapEyes;
    }

    void SetVideoPresentedByCompositor(bool on) override { m_videoFromCompositor = on; }

    bool IsVideoPresentedByCompositor() const override { return m_videoFromCompositor; }

    bool WantsVideoEquirectLayer() const override {
        // SBS ERP is already equirect — blit each half into an Equirect2 layer and let
        // the compositor sample the sphere (4XVR-style). Keep fisheye on the projection
        // path for now (unwrap + stab are heavier / less proven here).
        return m_options && m_options->VideoMode == "SBS-ERP-VR180";
    }

    void SetVideoWidthHeight(int32_t videoWidth, int32_t videoHeight) override {
        m_videoWidth = videoWidth;
        m_videoHeight = videoHeight;
    }

    void ResetInterpHistory() {
        m_histCount[0] = m_histCount[1] = 0;
        m_histSlot[0] = m_histSlot[1] = 0;
        m_histMediaUs[0][0] = m_histMediaUs[0][1] = -1;
        m_histMediaUs[1][0] = m_histMediaUs[1][1] = -1;
        m_lastSubmittedT = -1.f;
    }

    /** 2 = one shared plane pair (SBS ERP / Q3U TB keep both eyes in one decoded
     *  frame), 4 = prev+curr per eye (OSV dual track). */
    int InterpHistSlots() const { return IsSinglePlaneVideoMode() ? 2 : 4; }

    /**
     * History planes are what the crossfade actually samples, so they must be 1:1
     * with the decoded frame. The old 2048 (TB 4096) long-edge cap was ~2x under
     * the eye buffer, which is exactly what made slow-mo look soft with hard
     * stairs; 8K SBS used to blend at half resolution and upscale 2x. 1:1 costs
     * 236MB (4 x 3840^2 RGBA8), so only sources that would blow the budget shrink.
     */
    void ClampInterpHistSize(int& w, int& h) const {
        static constexpr int64_t kBudgetBytes = 256LL << 20;
        const int slots = std::max(1, InterpHistSlots());
        const int64_t bytes = (int64_t)w * (int64_t)h * 4 * slots;
        if (bytes <= kBudgetBytes) return;
        const double shrink = std::sqrt((double)kBudgetBytes / (double)bytes);
        w = std::max(1, (int)((double)w * shrink));
        h = std::max(1, (int)((double)h * shrink));
    }

    /** 1:1 history size for the fisheye path (OSV 190 / Q3U TB). */
    void FisheyeInterpHistSize(bool tbFish, int& outW, int& outH) const {
        int w = m_videoWidth > 0 ? m_videoWidth : (tbFish ? 1920 : 2880);
        int h = m_videoHeight > 0 ? m_videoHeight : (tbFish ? 3840 : 2880);
        ClampInterpHistSize(w, h);
        outW = w;
        outH = h;
    }

    int FisheyeInterpHistW(bool tbFish) const {
        int w = 0, h = 0;
        FisheyeInterpHistSize(tbFish, w, h);
        return w;
    }

    int FisheyeInterpHistH(bool tbFish) const {
        int w = 0, h = 0;
        FisheyeInterpHistSize(tbFish, w, h);
        return h;
    }

    void EnsureInterpTargets(int w, int h) {
        if (w <= 0 || h <= 0) return;
        ClampInterpHistSize(w, h);
        const int slots = std::max(1, InterpHistSlots());
        if (m_histTex[0][0] != 0 && m_histW == w && m_histH == h && m_histSlots == slots) return;
        if (m_histTex[0][0] != 0) glDeleteTextures(4, &m_histTex[0][0]);
        memset(m_histTex, 0, sizeof(m_histTex));
        glGenTextures(slots, &m_histTex[0][0]);
        for (int i = 0; i < slots; i++) {
            GLuint tex = (&m_histTex[0][0])[i];
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        }
        glBindTexture(GL_TEXTURE_2D, 0);
        m_histW = w;
        m_histH = h;
        m_histSlots = slots;
        ResetInterpHistory();
        Log::Write(Log::Level::Info,
                   Fmt("slow-mo frame interp history %dx%d x%d (%.1f MB)", w, h, slots,
                       (double)w * (double)h * 4.0 * slots / (1024.0 * 1024.0)));
    }

    void CaptureInterpEye(int eye, int eyeIndex, bool sbsErp, bool fullFrame) {
        const int64_t ts = m_videoTsNs[eyeIndex];
        if (ts == 0 || m_histTex[eye][0] == 0) return;
        if (m_histGrade != m_gradeSerial) {
            m_histCount[0] = m_histCount[1] = 0;
            m_histGrade = m_gradeSerial;
        }
        const int held = m_histSlot[eye];
        if (m_histCount[eye] > 0 && m_histTs[eye][held] == ts) return;
        int slot = 0;
        if (m_histCount[eye] > 0) {
            const int64_t gap = ts - m_histTs[eye][held];
            // Allow wider media gaps during 0.2x (decoder may bunch frames).
            if (gap < 2000000LL || gap > 250000000LL) m_histCount[eye] = 0;
            else slot = 1 - held;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, m_swapchainFramebuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, m_histTex[eye][slot], 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
        glViewport(0, 0, m_histW, m_histH);
        glDisable(GL_BLEND);
        glDisable(GL_CULL_FACE);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(0.f, 0.f, 0.f, 1.f);
        glClear(GL_COLOR_BUFFER_BIT);
        DrawOesEquirect(fullFrame ? 0 : eye, eyeIndex, sbsErp, fullFrame);
        struct timespec wall{};
        clock_gettime(CLOCK_MONOTONIC, &wall);
        m_histArriveNs[eye][slot] =
                (int64_t)wall.tv_sec * 1000000000LL + (int64_t)wall.tv_nsec;
        m_histSlot[eye] = slot;
        m_histTs[eye][slot] = ts;
        if (m_histCount[eye] < 2) m_histCount[eye]++;
    }

    /** Copy current OES plane into hist for projection-path slow-mo (OSV / Q3U). */
    void CaptureOesPlane(int histEye, int eyeIndex) {
        if (!m_oesCopyProgram || histEye < 0 || histEye > 1 || eyeIndex < 0 || eyeIndex > 1) return;
        if (m_oesTex[eyeIndex] == 0 || m_histTex[histEye][0] == 0) return;
        const int64_t ts = m_videoTsNs[eyeIndex];
        if (ts == 0) return;
        if (m_histGrade != m_gradeSerial) {
            m_histCount[0] = m_histCount[1] = 0;
            m_histGrade = m_gradeSerial;
        }
        const int held = m_histSlot[histEye];
        if (m_histCount[histEye] > 0 && m_histTs[histEye][held] == ts) return;
        int slot = 0;
        if (m_histCount[histEye] > 0) {
            const int64_t gap = ts - m_histTs[histEye][held];
            if (gap < 2000000LL || gap > 250000000LL) m_histCount[histEye] = 0;
            else slot = 1 - held;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, m_swapchainFramebuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, m_histTex[histEye][slot], 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
        glViewport(0, 0, m_histW, m_histH);
        glDisable(GL_BLEND);
        glDisable(GL_CULL_FACE);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(0.f, 0.f, 0.f, 1.f);
        glClear(GL_COLOR_BUFFER_BIT);
        glUseProgram(m_oesCopyProgram);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_oesTex[eyeIndex]);
        glUniform1i(m_oesCopyVideoLoc, 0);
        glUniformMatrix4fv(m_oesCopyMatrixLoc, 1, GL_FALSE, m_texMatrix[eyeIndex]);
        glBindVertexArray(m_equirectVao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
        struct timespec wall{};
        clock_gettime(CLOCK_MONOTONIC, &wall);
        m_histArriveNs[histEye][slot] =
                (int64_t)wall.tv_sec * 1000000000LL + (int64_t)wall.tv_nsec;
        m_histSlot[histEye] = slot;
        m_histTs[histEye][slot] = ts;
        // Prefer player PTS (matches OsvStabMatrix); fall back to SurfaceTexture ns→us.
        int64_t mediaUs = (m_player && m_player->getPositionUs() >= 0) ? m_player->getPositionUs()
                                                                        : (ts > 0 ? ts / 1000 : -1);
        m_histMediaUs[histEye][slot] = mediaUs;
        if (m_histCount[histEye] < 2) m_histCount[histEye]++;
    }

    void DrawWarpedEye(int eye, float t) {
        const int curr = m_histSlot[eye];
        const int prev = (m_histCount[eye] >= 2) ? (1 - curr) : curr;
        const float shown = (m_histCount[eye] >= 2) ? t : 1.f;
        glUseProgram(m_warpProgram);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, m_histTex[eye][prev]);
        glUniform1i(m_warpPrevLoc, 0);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, m_histTex[eye][curr]);
        glUniform1i(m_warpCurrLoc, 1);
        glUniform1f(m_warpTLoc, shown);
        glBindVertexArray(m_equirectVao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);
    }

    void DrawOesEquirect(int eye, int eyeIndex, bool sbsErp, bool fullFrame = false) {
        const float centralH = kOsvFisheyeFovDeg * 0.017453292519943295f;
        const float upperV = kOsvFisheyeHalfFovRad;
        const float lowerV = -kOsvFisheyeHalfFovRad;
        glUseProgram(m_equirectProgram);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, m_oesTex[eyeIndex]);
        glUniform1i(m_eqVideoTexLoc, 0);
        glUniformMatrix4fv(m_eqTexMatrixLoc, 1, GL_FALSE, m_texMatrix[eyeIndex]);
        BindColorUniforms(m_eqColorModeLoc, m_eqLimitedLoc, m_eqExposureLoc, m_eqContrastLoc, m_eqGammaLoc, m_eqSatLoc);
        glUniform1f(m_eqCentralHLoc, centralH);
        glUniform1f(m_eqUpperVLoc, upperV);
        glUniform1f(m_eqLowerVLoc, lowerV);
        if (fullFrame) {
            // Whole SBS frame, 1:1. Each eye's Equirect2 subImage crops its half.
            glUniform1i(m_eqUnwrapLoc, 0);
            glUniform2f(m_eqUvScaleLoc, 1.f, 1.f);
            glUniform2f(m_eqUvOffsetLoc, 0.f, 0.f);
        } else if (sbsErp) {
            const bool leftHalf = m_swapEyes ? (eye != 0) : (eye == 0);
            glUniform1i(m_eqUnwrapLoc, 0);
            glUniform2f(m_eqUvScaleLoc, 0.5f, 1.f);
            glUniform2f(m_eqUvOffsetLoc, leftHalf ? 0.f : 0.5f, 0.f);
        } else {
            glUniform1i(m_eqUnwrapLoc, 1);
            glUniform2f(m_eqUvScaleLoc, 1.f, 1.f);
            glUniform2f(m_eqUvOffsetLoc, 0.f, 0.f);
        }
        glBindVertexArray(m_equirectVao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
    }

    void BindColorUniforms(GLint colorModeLoc, GLint limitedLoc, GLint exposureLoc, GLint contrastLoc, GLint gammaLoc,
                           GLint satLoc) {
        glUniform1i(colorModeLoc, m_colorMode);
        glUniform1i(limitedLoc, m_limitedExpand ? 1 : 0);
        glUniform1f(exposureLoc, m_exposure);
        glUniform1f(contrastLoc, m_contrast);
        glUniform1f(gammaLoc, m_gamma);
        glUniform1f(satLoc, m_saturation);
    }

    void RenderVideoEquirectEye(int eye, const XrSwapchainImageBaseHeader* swapchainImage, int64_t swapchainFormat, int width,
                                int height) override {
        if (!m_equirectProgram || !swapchainImage || width <= 0 || height <= 0) return;

        EnsureSwapEyesLoaded();
        const bool sbsErp = m_options && m_options->VideoMode == "SBS-ERP-VR180";
        const bool singlePlane = sbsErp || (m_options && (m_options->VideoMode == "200-FISHEYE-TB" || m_options->VideoMode == "2D"));
        const int eyeIndex = singlePlane ? 0 : ((eye == 1 && m_oesTex[1] != 0) ? 1 : 0);
        if (m_videoReady && !m_singlePlaneTexLatched) {
            JNIEnv* env = GetJniEnv();
            if (env) {
                UpdateOneEyeTexture(eyeIndex, env);
                if (singlePlane) m_singlePlaneTexLatched = true;
            }
        }

        // SBS uses one full-frame equirect image (eye < 0); crop L/R in the compositor.
        // Slow-mo FI must run on that full-frame path (slot 0), not the unused per-eye path.
        const bool fullFrame = eye < 0;
        const int histEye = fullFrame ? 0 : eye;
        const bool wantInterp =
                sbsErp && SlowMoInterpActive() && m_warpProgram && (fullFrame || eye >= 0);
        if (m_interpWasOn && !wantInterp) ResetInterpHistory();
        m_interpWasOn = wantInterp;
        if (wantInterp && histEye >= 0) {
            // Full coded frame, 1:1: the compositor crops each SBS half from this
            // one image, so a half-size history here was a 2x upscale (soft + stairs).
            EnsureInterpTargets(std::max(1, (int)((float)width * kSbsInterpHistScale)),
                                std::max(1, (int)((float)height * kSbsInterpHistScale)));
            CaptureInterpEye(histEye, eyeIndex, sbsErp, fullFrame);
        }

        glBindFramebuffer(GL_FRAMEBUFFER, m_swapchainFramebuffer);
        PrepareSwapchainFramebuffer(swapchainFormat);

        const uint32_t colorTexture = reinterpret_cast<const XrSwapchainImageOpenGLESKHR*>(swapchainImage)->image;
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTexture, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);

        glViewport(0, 0, width, height);
        glDisable(GL_BLEND);
        glDisable(GL_CULL_FACE);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(0.f, 0.f, 0.f, 1.f);
        glClear(GL_COLOR_BUFFER_BIT);

        if (wantInterp && histEye >= 0 && m_histCount[histEye] >= 1) {
            DrawWarpedEye(histEye, FrameInterpT());
        } else {
            DrawOesEquirect(fullFrame ? 0 : eye, eyeIndex, sbsErp, fullFrame);
        }

        if (m_showModePatch) {
            static const float kModeColor[][3] = {
                {1.f, 0.15f, 0.15f}, {0.15f, 1.f, 0.2f}, {0.2f, 0.4f, 1.f},
                {1.f, 0.9f, 0.15f},  {1.f, 0.2f, 1.f},  {1.f, 1.f, 1.f},
            };
            const int mode = std::max(0, std::min(m_colorMode, 5));
            const int bar = std::max(32, width / 28);
            glEnable(GL_SCISSOR_TEST);
            glScissor(0, 0, bar, bar);
            glClearColor(kModeColor[mode][0], kModeColor[mode][1], kModeColor[mode][2], 1.f);
            glClear(GL_COLOR_BUFFER_BIT);
            glDisable(GL_SCISSOR_TEST);
        }

        glUseProgram(0);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }

    void RenderVideoEquirectFrame(const XrSwapchainImageBaseHeader* swapchainImage, int64_t swapchainFormat, int width,
                                  int height) override {
        RenderVideoEquirectEye(-1, swapchainImage, swapchainFormat, width, height);
    }

    void RenderHudOnly(const XrCompositionLayerProjectionView& layerView, const XrSwapchainImageBaseHeader* swapchainImage,
                       int64_t swapchainFormat, int eye) override {
        (void)eye;
        CHECK(layerView.subImage.imageArrayIndex == 0);

        glBindFramebuffer(GL_FRAMEBUFFER, m_swapchainFramebuffer);
        PrepareSwapchainFramebuffer(swapchainFormat);

        const uint32_t colorTexture = reinterpret_cast<const XrSwapchainImageOpenGLESKHR*>(swapchainImage)->image;
        const uint32_t depthTexture = GetDepthTexture(colorTexture);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTexture, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depthTexture, 0);

        glViewport(static_cast<GLint>(layerView.subImage.imageRect.offset.x),
                   static_cast<GLint>(layerView.subImage.imageRect.offset.y),
                   static_cast<GLsizei>(layerView.subImage.imageRect.extent.width),
                   static_cast<GLsizei>(layerView.subImage.imageRect.extent.height));

        glDisable(GL_CULL_FACE);
        glDisable(GL_DEPTH_TEST);
        glClearColor(0.f, 0.f, 0.f, 0.f);
        glClearDepthf(1.0f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

        const auto& pose = layerView.pose;
        XrMatrix4x4f proj;
        XrMatrix4x4f_CreateProjectionFov(&proj, GRAPHICS_OPENGL_ES, layerView.fov, 0.05f, 100.0f);
        XrMatrix4x4f toView;
        XrVector3f scale{1.f, 1.f, 1.f};
        XrMatrix4x4f_CreateTranslationRotationScale(&toView, &pose.position, &pose.orientation, &scale);
        XrMatrix4x4f view;
        XrMatrix4x4f_InvertRigidBody(&view, &toView);
        XrMatrix4x4f vp;
        XrMatrix4x4f_Multiply(&vp, &proj, &view);

        DrawPlaybackHud(layerView, vp);
        DrawScrubHint(layerView, vp);
        DrawBufferSpeedOverlay(layerView, vp);
        DrawRays(layerView, vp);

        glUseProgram(0);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }

    void DrawUIElement(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& mvp, float ndcL, float ndcR, float ndcB, float ndcT,
                       float r, float g, float b, float a = 1.0f,
                       int mode = 0, int timeSec = 0, int timeFmt = 0, GLuint labelTex = 0) {
        if (!m_uiProgram) return;
        const int ox = layerView.subImage.imageRect.offset.x;
        const int oy = layerView.subImage.imageRect.offset.y;
        const int w = layerView.subImage.imageRect.extent.width;
        const int h = layerView.subImage.imageRect.extent.height;

        glViewport(ox, oy, w, h);
        glUseProgram(m_uiProgram);
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        glDisable(GL_CULL_FACE);
        if (mode == 12 && labelTex != 0 && m_uiTexLoc >= 0) {
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, labelTex);
            glUniform1i(m_uiTexLoc, 0);
        }
        glDisable(GL_DEPTH_TEST);
        
        glUniformMatrix4fv(m_uiMVPLoc, 1, GL_FALSE, reinterpret_cast<const GLfloat*>(&mvp));
        glUniform4f(m_uiColorLoc, r, g, b, a);
        glUniform4f(m_uiRectLoc, ndcL, ndcR, ndcB, ndcT);
        float height = ndcT - ndcB;
        float radius = std::min(0.015f, height * 0.5f);
        glUniform1f(m_uiRadiusLoc, radius);
        float aspect = (float)w / (float)h;
        glUniform1f(m_uiAspectLoc, aspect);
        
        glUniform1i(m_uiModeLoc, mode);
        glUniform1i(m_uiTimeSecLoc, timeSec);
        glUniform1i(m_uiTimeFmtLoc, timeFmt);

        glBindVertexArray(0);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glDisable(GL_BLEND);
    }

    void HidePlaybackHud() {
        m_hudVisibleUntil = std::chrono::steady_clock::time_point{};
        m_volumeSliderOpen = false;
        m_moreMenuOpen = false;
        m_pendingPhotoSeekIndex = -1;
        // A modal confirmation must not leave the HUD half-dismissed.
        if (m_deleteConfirmOpen) CloseDeleteConfirmDialog();
    }

    void MoreButtonRect(float& outL, float& outR) const {
        if (m_photoMode) {
            outL = kHudMorePhotoL;
            outR = kHudMorePhotoR;
        } else {
            outL = kHudMoreVideoL;
            outR = kHudMoreVideoR;
        }
    }

    void DeleteMenuRect(float moreL, float moreR, float btnT, float& outL, float& outR, float& outB, float& outT) const {
        outL = moreL - 0.02f;
        // Wide enough for English "Delete"; Chinese 「删除」 still fits.
        outR = moreL + 0.22f;
        outB = btnT + 0.018f;
        outT = outB + 0.070f;
        (void)moreR;
    }

    std::string FetchHudDeleteLabel(JNIEnv* env, jclass cls) {
        if (!m_getHudDeleteLabelMid) {
            m_getHudDeleteLabelMid = env->GetMethodID(cls, "getHudDeleteLabel", "()Ljava/lang/String;");
        }
        if (!m_getHudDeleteLabelMid) return "Delete";
        jstring jlabel = (jstring)env->CallObjectMethod(m_options->Activity, m_getHudDeleteLabelMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return "Delete";
        }
        if (!jlabel) return "Delete";
        const char* utf = env->GetStringUTFChars(jlabel, nullptr);
        std::string out = utf ? utf : "Delete";
        if (utf) env->ReleaseStringUTFChars(jlabel, utf);
        env->DeleteLocalRef(jlabel);
        return out.empty() ? "Delete" : out;
    }

    void EnsureDeleteLabelTexture() {
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return;
        std::string label = FetchHudDeleteLabel(env, cls);
        if (m_deleteLabelTex != 0 && label == m_deleteLabelCached) {
            env->DeleteLocalRef(cls);
            return;
        }
        if (m_deleteLabelTex != 0) {
            glDeleteTextures(1, &m_deleteLabelTex);
            m_deleteLabelTex = 0;
            m_deleteLabelW = 0;
            m_deleteLabelH = 0;
        }
        m_deleteLabelTried = true;
        m_deleteLabelCached = label;
        if (!m_makeHudLabelMid) {
            m_makeHudLabelMid = env->GetMethodID(cls, "makeHudLabelRgba", "(Ljava/lang/String;I[I)Ljava/nio/ByteBuffer;");
        }
        if (!m_makeHudLabelMid) {
            env->DeleteLocalRef(cls);
            return;
        }
        jstring jtext = env->NewStringUTF(label.c_str());
        jintArray jwh = env->NewIntArray(2);
        jobject jbuf = env->CallObjectMethod(m_options->Activity, m_makeHudLabelMid, jtext, (jint)64, jwh);
        env->DeleteLocalRef(jtext);
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            if (jwh) env->DeleteLocalRef(jwh);
            return;
        }
        if (!jbuf || !jwh) {
            if (jwh) env->DeleteLocalRef(jwh);
            if (jbuf) env->DeleteLocalRef(jbuf);
            return;
        }
        jint wh[2] = {0, 0};
        env->GetIntArrayRegion(jwh, 0, 2, wh);
        env->DeleteLocalRef(jwh);
        void* ptr = env->GetDirectBufferAddress(jbuf);
        jlong cap = env->GetDirectBufferCapacity(jbuf);
        if (!ptr || wh[0] <= 0 || wh[1] <= 0 || cap < (jlong)wh[0] * wh[1] * 4) {
            env->DeleteLocalRef(jbuf);
            return;
        }
        glGenTextures(1, &m_deleteLabelTex);
        glBindTexture(GL_TEXTURE_2D, m_deleteLabelTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, wh[0], wh[1], 0, GL_RGBA, GL_UNSIGNED_BYTE, ptr);
        glBindTexture(GL_TEXTURE_2D, 0);
        m_deleteLabelW = wh[0];
        m_deleteLabelH = wh[1];
        env->DeleteLocalRef(jbuf);
    }

    std::string FetchHudString(const char* method, const char* signature, jmethodID& cached) {
        if (!m_options || !m_options->Activity) return std::string();
        JNIEnv* env = GetJniEnv();
        if (!env) return std::string();
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return std::string();
        if (!cached) cached = env->GetMethodID(cls, method, signature);
        // Missing method leaves a pending NoSuchMethodError; clear it so the next JNI
        // call cannot abort the process (the caller just sees an empty string).
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            cached = nullptr;
        }
        if (!cached) {
            env->DeleteLocalRef(cls);
            return std::string();
        }
        jstring value = (jstring)env->CallObjectMethod(m_options->Activity, cached);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            return std::string();
        }
        std::string out;
        if (value) {
            const char* utf = env->GetStringUTFChars(value, nullptr);
            if (utf) {
                out.assign(utf);
                env->ReleaseStringUTFChars(value, utf);
            }
            env->DeleteLocalRef(value);
        }
        env->DeleteLocalRef(cls);
        return out;
    }

    /** Same result handling as the old immediate-delete click (0=photo stayed … 4=none). */
    void RunDeleteCurrentMedia() {
        const int rc = DeleteCurrentMediaViaJni();
        if (rc == 1) {
            m_wantsExitPlayback = true;
        } else if (rc == 0) {
            m_adjacentAvailCached = false;
            m_swapEyesLoaded = false;
            EnsureSwapEyesLoaded();
            RefreshPhotoQueueInfo();
        }
    }

    /** Native marks a clip: hand start/end to Java; metadata (UID) is resolved off-thread. */
    bool AddShortViaJni(int64_t startUs, int64_t endUs) {
        if (!m_options || !m_options->Activity || !m_player) return false;
        if (endUs - startUs < kShortMinUs) return false;
        const int64_t durUs = m_player->getDurationUs();
        JNIEnv* env = GetJniEnv();
        if (!env) return false;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return false;
        if (!m_addShortMid) m_addShortMid = env->GetMethodID(cls, "addShort", "(JJJ)V");
        if (!m_addShortMid) {
            env->DeleteLocalRef(cls);
            return false;
        }
        env->CallVoidMethod(m_options->Activity, m_addShortMid, (jlong)startUs, (jlong)endUs, (jlong)durUs);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            return false;
        }
        env->DeleteLocalRef(cls);
        Log::Write(Log::Level::Info, Fmt("short marked [%lld,%lld] dur=%lld", (long long)startUs,
                                         (long long)endUs, (long long)durUs));
        return true;
    }

    bool DeleteShortViaJni(int64_t startUs) {
        if (!m_options || !m_options->Activity) return false;
        JNIEnv* env = GetJniEnv();
        if (!env) return false;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return false;
        if (!m_deleteShortAtMid) m_deleteShortAtMid = env->GetMethodID(cls, "deleteShortAt", "(J)Z");
        if (!m_deleteShortAtMid) {
            env->DeleteLocalRef(cls);
            return false;
        }
        jboolean ok = env->CallBooleanMethod(m_options->Activity, m_deleteShortAtMid, (jlong)startUs);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            return false;
        }
        env->DeleteLocalRef(cls);
        return ok == JNI_TRUE;
    }

    /** Refresh the red clip ranges from Java (throttled; force after add/delete). */
    void RefreshHudShorts(bool force = false) {
        const auto now = std::chrono::steady_clock::now();
        if (!force && now < m_hudShortsRefreshAt) return;
        m_hudShortsRefreshAt = now + std::chrono::milliseconds(400);
        if (m_photoMode || !m_player) {
            m_hudShorts.clear();
            return;
        }
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return;
        if (!m_getShortsForHudMid) {
            m_getShortsForHudMid = env->GetMethodID(cls, "getShortsForHud", "()[J");
        }
        if (!m_getShortsForHudMid) {
            env->DeleteLocalRef(cls);
            return;
        }
        jlongArray arr = (jlongArray)env->CallObjectMethod(m_options->Activity, m_getShortsForHudMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            arr = nullptr;
        }
        m_hudShorts.clear();
        if (arr) {
            const jsize n = env->GetArrayLength(arr);
            if (n >= 2) {
                std::vector<jlong> vals((size_t)n);
                env->GetLongArrayRegion(arr, 0, n, vals.data());
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                } else {
                    for (jsize i = 0; i + 1 < n; i += 2) {
                        if (vals[(size_t)i + 1] > vals[(size_t)i]) {
                            m_hudShorts.emplace_back((int64_t)vals[(size_t)i], (int64_t)vals[(size_t)i + 1]);
                        }
                    }
                }
            }
            env->DeleteLocalRef(arr);
        }
        env->DeleteLocalRef(cls);
    }

    int FindHudShortIndexAt(float t, int64_t durUs) const {
        if (durUs <= 0) return -1;
        const float tt = std::max(0.f, std::min(1.f, t));
        for (size_t i = 0; i < m_hudShorts.size(); i++) {
            const float a = (float)((double)m_hudShorts[i].first / (double)durUs);
            const float b = (float)((double)m_hudShorts[i].second / (double)durUs);
            if (tt >= a - 0.002f && tt <= b + 0.002f) return (int)i;
        }
        return -1;
    }

    void OpenShortDeleteConfirmDialog(int64_t startUs) {
        m_deleteConfirmText = FetchHudString("getHudShortDeleteConfirmText", "()Ljava/lang/String;",
                                             m_getHudShortDeleteConfirmTextMid);
        if (m_deleteConfirmText.empty()) m_deleteConfirmText = "Delete this short? This cannot be undone.";
        m_deleteConfirmTitle = FetchHudString("getHudShortDeleteTitle", "()Ljava/lang/String;",
                                              m_getHudShortDeleteTitleMid);
        if (m_deleteConfirmTitle.empty()) m_deleteConfirmTitle = "Delete short";
        m_deleteCancelLabel =
            FetchHudString("getHudCancelLabel", "()Ljava/lang/String;", m_getHudCancelLabelMid);
        if (m_deleteCancelLabel.empty()) m_deleteCancelLabel = "Cancel";
        m_deleteConfirmActionLabel =
            FetchHudString("getHudDeleteLabel", "()Ljava/lang/String;", m_getHudDeleteLabelMid);
        if (m_deleteConfirmActionLabel.empty()) m_deleteConfirmActionLabel = "Delete";
        m_shortDeleteConfirm = true;
        m_shortDeleteStartUs = startUs;
        m_deleteConfirmOpen = true;
        m_moreMenuOpen = false;
        m_volumeSliderOpen = false;
        m_hudHoverDelete = false;
        m_hudHoverDeleteYes = false;
        m_hudHoverDeleteNo = false;
        m_deleteConfirmMsgKey.clear();
        ShowPlaybackHud();
        Log::Write(Log::Level::Info, Fmt("short delete confirm open at %lld us", (long long)startUs));
    }

    void OpenDeleteConfirmDialog() {
        std::string msg = FetchHudString("getHudDeleteConfirmText", "()Ljava/lang/String;",
                                         m_getHudDeleteConfirmTextMid);
        if (msg.empty()) {
            // No entry / folder: Java shows the usual "cannot delete" toast.
            RunDeleteCurrentMedia();
            return;
        }
        m_deleteConfirmText = msg;
        m_deleteConfirmTitle =
            FetchHudString("getHudDeleteLabel", "()Ljava/lang/String;", m_getHudDeleteLabelMid);
        if (m_deleteConfirmTitle.empty()) m_deleteConfirmTitle = "Delete";
        m_deleteConfirmActionLabel = m_deleteConfirmTitle;
        m_deleteCancelLabel =
            FetchHudString("getHudCancelLabel", "()Ljava/lang/String;", m_getHudCancelLabelMid);
        if (m_deleteCancelLabel.empty()) m_deleteCancelLabel = "Cancel";
        m_shortDeleteConfirm = false;
        m_shortDeleteStartUs = -1;
        m_deleteConfirmOpen = true;
        m_moreMenuOpen = false;
        m_volumeSliderOpen = false;
        m_hudHoverDelete = false;
        m_hudHoverDeleteYes = false;
        m_hudHoverDeleteNo = false;
        m_deleteConfirmMsgKey.clear();
        ShowPlaybackHud();
        Log::Write(Log::Level::Info, Fmt("delete confirm open: %s", m_deleteConfirmText.c_str()));
    }

    void CloseDeleteConfirmDialog() {
        m_deleteConfirmOpen = false;
        m_shortDeleteConfirm = false;
        m_shortDeleteStartUs = -1;
        m_hudHoverDeleteYes = false;
        m_hudHoverDeleteNo = false;
        m_deleteConfirmText.clear();
        m_deleteConfirmMsgKey.clear();
        if (m_deleteConfirmMsgTex != 0) {
            glDeleteTextures(1, &m_deleteConfirmMsgTex);
            m_deleteConfirmMsgTex = 0;
        }
        m_deleteConfirmMsgW = 0;
        m_deleteConfirmMsgH = 0;
    }

    /**
     * Wrapped confirmation message as a RGBA texture. Regenerated only when the
     * string or the requested pixel size changes; overlong names ellipsize in Java.
     */
    void EnsureDeleteConfirmMessageTexture(int px, int maxWidthPx) {
        if (!m_deleteConfirmOpen || m_deleteConfirmText.empty() || px <= 0 || maxWidthPx <= 0) return;
        char prefix[64];
        snprintf(prefix, sizeof(prefix), "%d|%d|%d|", px, maxWidthPx, kHudDialogMsgMaxLines);
        const std::string key = std::string(prefix) + m_deleteConfirmText;
        if (m_deleteConfirmMsgTex != 0 && key == m_deleteConfirmMsgKey) return;
        if (m_deleteConfirmMsgTex != 0) {
            glDeleteTextures(1, &m_deleteConfirmMsgTex);
            m_deleteConfirmMsgTex = 0;
            m_deleteConfirmMsgW = 0;
            m_deleteConfirmMsgH = 0;
        }
        m_deleteConfirmMsgKey.clear();
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return;
        if (!m_makeHudDialogTextMid) {
            m_makeHudDialogTextMid = env->GetMethodID(
                cls, "makeHudDialogTextRgba", "(Ljava/lang/String;III[I)Ljava/nio/ByteBuffer;");
        }
        if (!m_makeHudDialogTextMid) {
            env->DeleteLocalRef(cls);
            return;
        }
        jstring jtext = env->NewStringUTF(m_deleteConfirmText.c_str());
        jintArray jwh = env->NewIntArray(2);
        jobject jbuf = (jtext && jwh) ? env->CallObjectMethod(m_options->Activity, m_makeHudDialogTextMid,
                                                              jtext, (jint)px, (jint)maxWidthPx,
                                                              (jint)kHudDialogMsgMaxLines, jwh)
                                      : nullptr;
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (jtext) env->DeleteLocalRef(jtext);
        jint wh[2] = {0, 0};
        if (jbuf && jwh) {
            env->GetIntArrayRegion(jwh, 0, 2, wh);
            // Upload before dropping the buffer ref: GC could otherwise free the pixels.
            void* ptr = env->GetDirectBufferAddress(jbuf);
            const jlong cap = env->GetDirectBufferCapacity(jbuf);
            if (ptr && wh[0] > 0 && wh[1] > 0 && cap >= (jlong)wh[0] * wh[1] * 4) {
                glGenTextures(1, &m_deleteConfirmMsgTex);
                glBindTexture(GL_TEXTURE_2D, m_deleteConfirmMsgTex);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, wh[0], wh[1], 0, GL_RGBA, GL_UNSIGNED_BYTE, ptr);
                glBindTexture(GL_TEXTURE_2D, 0);
                m_deleteConfirmMsgW = wh[0];
                m_deleteConfirmMsgH = wh[1];
                m_deleteConfirmMsgKey = key;
            }
        }
        if (jwh) env->DeleteLocalRef(jwh);
        if (jbuf) env->DeleteLocalRef(jbuf);
        env->DeleteLocalRef(cls);
    }

    // ------------------------------------------------------------------
    // Font-based HUD text
    //
    // Times, buffer speed and the slow-mo label used to be 7-segment glyphs
    // evaluated in the fragment shader. Their stroke width was a fixed fraction
    // of the glyph box, so they only looked right at one eye-buffer resolution
    // and went thin/ragged as soon as the swapchain size changed. They are now
    // rasterized by Android's text stack at the pixel height they actually
    // cover on screen, cached as textures and drawn as textured quads.
    // ------------------------------------------------------------------
    struct HudTextTexture {
        std::string key;
        GLuint tex{0};
        int w{0};
        int h{0};
        uint64_t lastUse{0};
    };

    /** Font pixel size whose cap height covers glyphH local units. */
    static int HudTextPixelSize(float glyphH, float pxY) {
        // Roboto bold cap height is ~0.71 em.
        if (pxY <= 1.f || glyphH <= 0.f) return 0;
        const int px = (int)std::lround(glyphH * pxY / 0.71f);
        return std::max(12, std::min(px, 192));
    }

    /**
     * Pixels covered by one local HUD unit, per axis. A local unit is `scaleM`
     * metres on the quad plane and the plane sits `distM` in front of the eye, so
     * tan(angle) = local * scaleM / distM. X and Y are tracked separately: the eye
     * buffer is not guaranteed to have square pixels (FOV spans rarely match the
     * swapchain aspect), and sharing one value would stretch the glyphs.
     */
    struct HudPixelScale {
        float x{0.f};
        float y{0.f};
    };

    static HudPixelScale HudPixelScaleFor(const XrCompositionLayerProjectionView& layerView, float scaleM, float distM) {
        HudPixelScale s;
        if (distM <= 0.001f) return s;
        const XrFovf& f = layerView.fov;
        const float spanX = tanf(f.angleRight) - tanf(f.angleLeft);
        const float spanY = tanf(f.angleUp) - tanf(f.angleDown);
        if (spanX < 1e-4f || spanY < 1e-4f) return s;
        const float w = (float)layerView.subImage.imageRect.extent.width;
        const float h = (float)layerView.subImage.imageRect.extent.height;
        const float k = scaleM / distM;
        s.x = (w / spanX) * k;
        s.y = (h / spanY) * k;
        return s;
    }

    /** "12:34" (hms=false) or "1:02:03" (hms=true). */
    static std::string HudTextClock(int seconds, bool hms) {
        if (seconds < 0) seconds = 0;
        char buf[32];
        if (hms) {
            snprintf(buf, sizeof(buf), "%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
        } else {
            snprintf(buf, sizeof(buf), "%d:%02d", seconds / 60, seconds % 60);
        }
        return std::string(buf);
    }

    /**
     * Cached RGBA texture for `text` rasterized at `px`. 0 when unavailable.
     * `maxWidthPx` > 0 selects the single-line title rasterizer, which ellipsizes the
     * string to that width; the plain text rasterizer would return an arbitrarily wide
     * strip and a long file name would run off the HUD.
     */
    GLuint AcquireHudTextTexture(const std::string& text, int px, int& outW, int& outH,
                                 int maxWidthPx = 0) {
        outW = 0;
        outH = 0;
        if (text.empty() || px <= 0) return 0;
        const bool title = maxWidthPx > 0;
        char prefix[64];
        if (title) {
            snprintf(prefix, sizeof(prefix), "t|%d|%d|", px, maxWidthPx);
        } else {
            snprintf(prefix, sizeof(prefix), "%d|", px);
        }
        const std::string key = std::string(prefix) + text;
        const uint64_t tick = ++m_hudTextTick;
        for (auto& e : m_hudTextCache) {
            if (e.key == key) {
                e.lastUse = tick;
                outW = e.w;
                outH = e.h;
                return e.tex;
            }
        }
        if (!m_options || !m_options->Activity) return 0;
        JNIEnv* env = GetJniEnv();
        if (!env) return 0;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return 0;
        jmethodID& mid = title ? m_makeHudTitleMid : m_makeHudTextMid;
        if (!mid) {
            mid = title
                      ? env->GetMethodID(cls, "makeHudTitleRgba",
                                         "(Ljava/lang/String;II[I)Ljava/nio/ByteBuffer;")
                      : env->GetMethodID(cls, "makeHudTextRgba",
                                         "(Ljava/lang/String;I[I)Ljava/nio/ByteBuffer;");
        }
        // A missing method leaves a pending NoSuchMethodError; clear it here instead of
        // letting the next JNI call (or the VM on teardown) abort the process.
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            return 0;
        }
        if (!mid) {
            env->DeleteLocalRef(cls);
            return 0;
        }
        jstring jtext = env->NewStringUTF(text.c_str());
        jintArray jwh = env->NewIntArray(2);
        jobject jbuf = nullptr;
        if (jtext && jwh) {
            jbuf = title ? env->CallObjectMethod(m_options->Activity, mid, jtext, (jint)px, (jint)maxWidthPx, jwh)
                         : env->CallObjectMethod(m_options->Activity, mid, jtext, (jint)px, jwh);
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (jtext) env->DeleteLocalRef(jtext);

        GLuint tex = 0;
        jint wh[2] = {0, 0};
        if (jbuf && jwh) {
            env->GetIntArrayRegion(jwh, 0, 2, wh);
            // Upload while the direct buffer is still referenced: deleting the local
            // ref first would let GC free the pixels before glTexImage2D copies them.
            void* ptr = env->GetDirectBufferAddress(jbuf);
            const jlong cap = env->GetDirectBufferCapacity(jbuf);
            if (ptr && wh[0] > 0 && wh[1] > 0 && cap >= (jlong)wh[0] * wh[1] * 4) {
                constexpr size_t kMaxHudTextTextures = 24;
                if (m_hudTextCache.size() >= kMaxHudTextTextures) {
                    auto oldest = std::min_element(
                        m_hudTextCache.begin(), m_hudTextCache.end(),
                        [](const HudTextTexture& a, const HudTextTexture& b) { return a.lastUse < b.lastUse; });
                    if (oldest != m_hudTextCache.end()) {
                        if (oldest->tex) glDeleteTextures(1, &oldest->tex);
                        m_hudTextCache.erase(oldest);
                    }
                }
                glGenTextures(1, &tex);
                glBindTexture(GL_TEXTURE_2D, tex);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, wh[0], wh[1], 0, GL_RGBA, GL_UNSIGNED_BYTE, ptr);
                glBindTexture(GL_TEXTURE_2D, 0);
                HudTextTexture entry;
                entry.key = key;
                entry.tex = tex;
                entry.w = wh[0];
                entry.h = wh[1];
                entry.lastUse = tick;
                m_hudTextCache.push_back(std::move(entry));
                outW = wh[0];
                outH = wh[1];
            }
        }
        if (jwh) env->DeleteLocalRef(jwh);
        if (jbuf) env->DeleteLocalRef(jbuf);
        env->DeleteLocalRef(cls);
        return tex;
    }

    /** Width in local units of `text` drawn at glyphH. 0 when unavailable. */
    float MeasureHudTextWidth(const std::string& text, const HudPixelScale& ps, float glyphH) {
        const int px = HudTextPixelSize(glyphH, ps.y);
        if (px <= 0 || text.empty() || ps.x <= 0.f) return 0.f;
        int w = 0, h = 0;
        if (AcquireHudTextTexture(text, px, w, h) == 0 || w <= 0) return 0.f;
        return (float)w / ps.x;
    }

    /**
     * Draw a font-rasterized string. `anchorX/anchorY` are in the HUD's local units
     * (the same space the 7-segment modes used). align: 0=left, 1=center, 2=right.
     * Returns false when the texture could not be built so callers can fall back.
     */
    bool DrawHudText(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& mvp,
                     const std::string& text, const HudPixelScale& ps, float anchorX, float anchorY, float glyphH,
                     int align, float r, float g, float b, float a = 1.0f) {
        const int px = HudTextPixelSize(glyphH, ps.y);
        if (px <= 0 || text.empty() || ps.x <= 0.f || ps.y <= 0.f) return false;
        int tw = 0, th = 0;
        const GLuint tex = AcquireHudTextTexture(text, px, tw, th);
        if (tex == 0 || tw <= 0 || th <= 0) return false;
        // The quad is sized from the rasterized texture so one texel maps to one
        // eye-buffer pixel: LINEAR never has to invent or drop detail.
        const float quadW = (float)tw / ps.x;
        const float quadH = (float)th / ps.y;
        float left = anchorX;
        if (align == 1) {
            left -= quadW * 0.5f;
        } else if (align == 2) {
            left -= quadW;
        }
        const float bottom = anchorY - quadH * 0.5f;
        DrawUIElement(layerView, mvp, left, left + quadW, bottom, bottom + quadH, r, g, b, a, 12, 0, 0, tex);
        return true;
    }

    /**
     * Cache the current media title (file name only). Called from the HUD draw path, so
     * it must stay cheap after the first success; a failed lookup retries at most once a
     * second instead of once per frame (activity/queue not ready yet).
     */
    void RefreshHudTitle(bool force) {
        if (!force && !m_hudTitle.empty()) return;
        const auto now = std::chrono::steady_clock::now();
        if (!force && now < m_hudTitleRetryAt) return;
        const std::string title =
            FetchHudString("getHudMediaTitle", "()Ljava/lang/String;", m_getHudMediaTitleMid);
        if (title.empty()) {
            // The file changed but Java could not name it (yet): drop the stale name.
            if (force) m_hudTitle.clear();
            m_hudTitleRetryAt = now + std::chrono::milliseconds(1000);
            return;
        }
        if (title != m_hudTitle) {
            m_hudTitle = title;
            Log::Write(Log::Level::Info, Fmt("hud title: %s", title.c_str()));
        }
        m_hudTitleRetryAt = {};
    }

    /**
     * One-line file name centered above the progress bar. The Java rasterizer ellipsizes
     * to kHudTitleMaxW, so the quad never grows past the strip however long the name is.
     */
    void DrawHudTitle(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp,
                      const HudPixelScale& ps, float progressT) {
        if (m_hudTitle.empty() || ps.x <= 0.f || ps.y <= 0.f) return;
        const int px = HudTextPixelSize(kHudTitleGlyphH, ps.y);
        if (px <= 0) return;
        const int maxWidthPx = std::max(64, (int)std::lround(kHudTitleMaxW * ps.x));
        int tw = 0, th = 0;
        const GLuint tex = AcquireHudTextTexture(m_hudTitle, px, tw, th, maxWidthPx);
        if (tex == 0 || tw <= 0 || th <= 0) return;
        const float quadW = (float)tw / ps.x;
        const float quadH = (float)th / ps.y;
        const float cx = (kHudProgressL + kHudProgressR) * 0.5f;
        const float midY = progressT + kHudTitleGap + kHudTitleLineH * 0.5f;
        DrawUIElement(layerView, hudMvp, cx - quadW * 0.5f, cx + quadW * 0.5f, midY - quadH * 0.5f,
                      midY + quadH * 0.5f, 1.f, 1.f, 1.f, 0.94f, 12, 0, 0, tex);
    }

    void DrawMoreMenu(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp,
                      float btnB, float btnT) {
        float moreL = 0.f, moreR = 0.f;
        MoreButtonRect(moreL, moreR);
        const float wR = 1.0f, wG = 1.0f, wB = 1.0f;
        if (m_hudHoverMore || m_moreMenuOpen) {
            DrawUIElement(layerView, hudMvp, moreL - 0.008f, moreR + 0.008f, btnB - 0.008f, btnT + 0.008f, wR, wG, wB,
                          0.22f, 0);
        }
        DrawUIElement(layerView, hudMvp, moreL, moreR, btnB, btnT, wR, wG, wB, 0.95f, 10);

        if (!m_moreMenuOpen) return;
        EnsureDeleteLabelTexture();
        float dL, dR, dB, dT;
        DeleteMenuRect(moreL, moreR, btnT, dL, dR, dB, dT);
        // Dark panel like browser overflow menu
        DrawUIElement(layerView, hudMvp, dL - 0.006f, dR + 0.006f, dB - 0.006f, dT + 0.006f, 0.06f, 0.06f, 0.09f, 0.92f, 0);
        if (m_hudHoverDelete) {
            DrawUIElement(layerView, hudMvp, dL, dR, dB, dT, 0.55f, 0.18f, 0.16f, 0.55f, 0);
        } else {
            DrawUIElement(layerView, hudMvp, dL, dR, dB, dT, 0.10f, 0.10f, 0.14f, 0.95f, 0);
        }
        if (m_deleteLabelTex != 0) {
            const float aspect = (m_deleteLabelH > 0)
                                     ? ((float)m_deleteLabelW / (float)m_deleteLabelH)
                                     : 2.f;
            const float textH = (dT - dB) * 0.55f;
            const float textW = textH * aspect;
            const float cx = (dL + dR) * 0.5f;
            const float cy = (dB + dT) * 0.5f;
            DrawUIElement(layerView, hudMvp, cx - textW * 0.5f, cx + textW * 0.5f, cy - textH * 0.5f, cy + textH * 0.5f,
                          0.91f, 0.92f, 0.93f, 1.0f, 12, 0, 0, m_deleteLabelTex);
        } else {
            // Fallback trash icon if label texture missing
            DrawUIElement(layerView, hudMvp, dL + 0.04f, dR - 0.04f, dB + 0.012f, dT - 0.012f, 0.91f, 0.35f, 0.30f, 1.0f,
                          11);
        }
    }

    void DrawDeleteConfirmButton(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp,
                                 float l, float r, bool hover, float cr, float cg, float cb,
                                 const std::string& label, const HudPixelScale& ps) {
        const float b = kHudDialogBtnB;
        const float t = b + kHudDialogBtnH;
        if (hover) {
            DrawUIElement(layerView, hudMvp, l - kHudDialogBtnHoverPad, r + kHudDialogBtnHoverPad,
                          b - kHudDialogBtnHoverPad, t + kHudDialogBtnHoverPad, 1.f, 1.f, 1.f, 0.25f, 0);
        }
        DrawUIElement(layerView, hudMvp, l, r, b, t, cr, cg, cb, hover ? 1.0f : 0.92f, 0);
        // Buttons stay usable when the font stack is unavailable (text simply missing).
        DrawHudText(layerView, hudMvp, label, ps, (l + r) * 0.5f, (b + t) * 0.5f, kHudDialogBtnGlyphH, 1, 1.f,
                    1.f, 1.f, 1.f);
    }

    void DrawDeleteConfirmDialog(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp) {
        if (!m_deleteConfirmOpen) return;
        const HudPixelScale ps = HudPixelScaleFor(layerView, 1.5f, 1.5f);
        const float cx = (kHudDialogL + kHudDialogR) * 0.5f;

        // Solid panel only: no scrim behind it, so the transport strip stays as bright as
        // before (its buttons are still blocked by the modal input handling above).
        DrawUIElement(layerView, hudMvp, kHudDialogL, kHudDialogR, kHudDialogB, kHudDialogT, 0.06f, 0.06f, 0.09f,
                      0.96f, 0);
        // Thin rule under the title.
        DrawUIElement(layerView, hudMvp, kHudDialogL + kHudDialogRuleInset, kHudDialogR - kHudDialogRuleInset,
                      kHudDialogMsgT + kHudDialogRuleGap,
                      kHudDialogMsgT + kHudDialogRuleGap + kHudDialogRuleThick, 1.f, 1.f, 1.f, 0.18f, 0);

        // Title: Delete / 删除.
        DrawHudText(layerView, hudMvp, m_deleteConfirmTitle, ps, cx, kHudDialogT - kHudDialogTitleDy,
                    kHudDialogTitleGlyphH, 1, 1.f, 1.f, 1.f, 1.f);

        // Wrapped body, same copy as the browser dialog.
        const int msgPx = HudTextPixelSize(kHudDialogMsgGlyphH, ps.y);
        const int msgMaxWidthPx =
            std::max(64, (int)std::lround((kHudDialogR - kHudDialogL - kHudDialogMsgPadX * 2.f) * ps.x));
        EnsureDeleteConfirmMessageTexture(msgPx, msgMaxWidthPx);
        const float msgBottom = kHudDialogBtnB + kHudDialogBtnH + kHudDialogMsgBottomGap;
        const float msgMidY = (kHudDialogMsgT + msgBottom) * 0.5f;
        if (m_deleteConfirmMsgTex != 0) {
            const float quadW = (float)m_deleteConfirmMsgW / ps.x;
            const float quadH = (float)m_deleteConfirmMsgH / ps.y;
            DrawUIElement(layerView, hudMvp, cx - quadW * 0.5f, cx + quadW * 0.5f, msgMidY - quadH * 0.5f,
                          msgMidY + quadH * 0.5f, 1.f, 1.f, 1.f, 0.94f, 12, 0, 0, m_deleteConfirmMsgTex);
        } else {
            // Single-line fallback if the wrapped texture could not be built.
            DrawHudText(layerView, hudMvp, m_deleteConfirmText, ps, cx, msgMidY, kHudDialogMsgGlyphH, 1, 1.f, 1.f,
                        1.f, 0.94f);
        }

        // Cancel (neutral) on the left, Delete (red) on the right — same order as the browser dialog.
        DrawDeleteConfirmButton(layerView, hudMvp, kHudDialogCancelL, kHudDialogCancelR, m_hudHoverDeleteNo, 0.16f,
                                0.16f, 0.20f, m_deleteCancelLabel, ps);
        DrawDeleteConfirmButton(layerView, hudMvp, kHudDialogDeleteL, kHudDialogDeleteR, m_hudHoverDeleteYes, 0.62f,
                                0.16f, 0.14f,
                                m_deleteConfirmActionLabel.empty() ? m_deleteConfirmTitle : m_deleteConfirmActionLabel,
                                ps);
    }

    /** Place the transport strip 1.5 m in front of the current view. */
    void RepositionHud() {
        const XrVector3f fwd = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, 0.f, -1.f});
        const XrVector3f pos = m_lastViewPose.position;
        const XrVector3f hudPos = {pos.x + fwd.x * 1.5f, pos.y + fwd.y * 1.5f, pos.z + fwd.z * 1.5f};
        const XrVector3f scale = {1.5f, 1.5f, 1.0f};
        m_hudPose.position = hudPos;
        m_hudPose.orientation = m_lastViewPose.orientation;
        XrMatrix4x4f_CreateTranslationRotationScale(&m_hudModelMatrix, &hudPos, &m_lastViewPose.orientation, &scale);
        m_hudMatrixValid = true;
    }

    void ShowPlaybackHud(float seconds = kHudShowSeconds, bool forceOverride = false) {
        // Also place when matrix is missing: photo favorite toast sets favUntil *before*
        // this call, so IsPlaybackHudVisible() is already true and used to skip placement.
        if (!IsPlaybackHudVisible() || !m_hudMatrixValid) {
            RepositionHud();
        }
        auto newTime = std::chrono::steady_clock::now() + std::chrono::milliseconds((int)(seconds * 1000.f));
        if (forceOverride || newTime > m_hudVisibleUntil) {
            m_hudVisibleUntil = newTime;
        }
    }

    bool IsFavoriteToastVisible() const {
        return std::chrono::steady_clock::now() < m_favToastUntil;
    }

    bool IsPlaybackHudVisible() const {
        // The delete prompt is modal: keep the HUD (and the prompt) on screen until
        // the user picks Delete or Cancel / clicks outside.
        if (m_deleteConfirmOpen) return true;
        // A squeeze holds the HUD up for aiming, unless that squeeze already clicked it away.
        if ((m_triggerHeld[0] || m_triggerHeld[1]) && !m_hudClosedByClick) return true;
        if (IsFavoriteToastVisible()) return true;
        return std::chrono::steady_clock::now() < m_hudVisibleUntil;
    }

    // Thumbstick scrub: tiny head-locked bar, not the transport HUD.
    bool IsScrubHintVisible() const {
        if (m_photoMode || !m_player) return false;
        // Hold-to-mark also uses the small bar instead of the full transport HUD:
        // the user is recording a range, not aiming at buttons.
        if (m_shortMarking) return true;
        if (m_seekingHand >= 0) return true;
        return std::chrono::steady_clock::now() < m_scrubHintUntil;
    }

    void DrawRays(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& vp) {
        if (!IsPlaybackHudVisible() || IsScrubHintVisible()) return;
        
        for (int i = 0; i < 2; i++) {
            if (!m_lastAimValid[i]) continue;
            
            // Build base model matrix at controller pose
            XrMatrix4x4f baseModel;
            XrVector3f scaleOne = {1.f, 1.f, 1.f};
            XrMatrix4x4f_CreateTranslationRotationScale(&baseModel, &m_lastAimPoses[i].position, &m_lastAimPoses[i].orientation, &scaleOne);
            
            // Map UI quad (x, y in [-1, 1], z=0) to a ray pointing along -Z
            XrMatrix4x4f rotX;
            XrMatrix4x4f_CreateRotation(&rotX, 90.f, 0.f, 0.f); 
            XrMatrix4x4f trans;
            XrMatrix4x4f_CreateTranslation(&trans, 0.f, -1.0f, 0.f); 
            XrMatrix4x4f localScale;
            XrMatrix4x4f_CreateScale(&localScale, 0.002f, 2.0f / 2.0f, 1.0f); // 2mm width, 2m length

            XrMatrix4x4f localM, tempM;
            XrMatrix4x4f_Multiply(&tempM, &trans, &localScale);
            XrMatrix4x4f_Multiply(&localM, &rotX, &tempM);

            XrMatrix4x4f model;
            XrMatrix4x4f_Multiply(&model, &baseModel, &localM);
            
            XrMatrix4x4f mvp;
            XrMatrix4x4f_Multiply(&mvp, &vp, &model);
            
            // Draw a white/gray ray
            DrawUIElement(layerView, mvp, -1.0f, 1.0f, -1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.5f, 0);
            
            // Draw a cross quad (rotate 90 degrees around Z)
            XrMatrix4x4f rotZ;
            XrMatrix4x4f_CreateRotation(&rotZ, 0.f, 0.f, 90.f);
            XrMatrix4x4f localM2;
            XrMatrix4x4f_Multiply(&localM2, &localM, &rotZ);
            XrMatrix4x4f_Multiply(&model, &baseModel, &localM2);
            XrMatrix4x4f_Multiply(&mvp, &vp, &model);
            DrawUIElement(layerView, mvp, -1.0f, 1.0f, -1.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0.5f, 0);
        }
    }

    void DrawFavoriteToast(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp) {
        if (!IsFavoriteToastVisible()) return;
        // Filled red heart when favorited; white hollow heart when unfavorited.
        if (m_favToastOn) {
            DrawUIElement(layerView, hudMvp, -0.05f, 0.05f, -0.28f, -0.18f, 0.90f, 0.22f, 0.21f, 1.0f, 6, 0, 1);
        } else {
            DrawUIElement(layerView, hudMvp, -0.05f, 0.05f, -0.28f, -0.18f, 1.0f, 1.0f, 1.0f, 0.92f, 6, 0, 0);
        }
    }

    // Gray plate behind the whole transport strip (progress bar, times, buttons).
    // Drawn first so every element in DrawPlaybackHud/DrawPhotoPlaybackHud sits on it.
    // The plate grows upward while a flyout (volume slider, delete menu) is open so the
    // flyout keeps the same backing.
    void DrawHudBackdrop(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp,
                         float progressT, float buttonT) {
        float top = progressT + kHudBackdropPadT;
        // One extra row for the file name above the progress bar.
        if (!m_hudTitle.empty()) {
            top = std::max(top, progressT + kHudTitleGap + kHudTitleLineH + kHudTitlePadT);
        }
        if (m_volumeSliderOpen) top = std::max(top, buttonT + 0.012f + 0.13f + 0.020f);
        if (m_moreMenuOpen) top = std::max(top, buttonT + 0.018f + 0.070f + 0.020f);
        const float bottom = -0.43f + kHudControlsDy - kHudBackdropPadB;
        DrawUIElement(layerView, hudMvp, kHudBackdropL, kHudBackdropR, bottom, top, kHudBackdropGrayR,
                      kHudBackdropGrayG, kHudBackdropGrayB, kHudBackdropAlpha, 0);
    }

    void DrawPhotoPlaybackHud(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp) {
        RefreshPhotoQueueInfo();
        EnsureAdjacentAvailability();
        // Browsing photos changes the file without restarting the session: refetch the
        // HUD title whenever the queue index moves.
        if (m_photoIndex >= 0 && m_photoIndex != m_hudTitlePhotoIndex) {
            m_hudTitlePhotoIndex = m_photoIndex;
            RefreshHudTitle(true);
        }
        RefreshHudTitle(false);

        const int count = m_photoCount;
        const int displayIdx = (m_pendingPhotoSeekIndex >= 0) ? m_pendingPhotoSeekIndex : m_photoIndex;
        float progress = 0.f;
        if (count <= 1) {
            progress = count == 1 ? 1.f : 0.f;
        } else if (displayIdx >= 0) {
            progress = std::max(0.f, std::min(1.f, (float)displayIdx / (float)(count - 1)));
        }

        const HudPixelScale hudPx = HudPixelScaleFor(layerView, 1.5f, 1.5f);
        const float pB = -0.37f + kHudTransportDy;
        const float pT = -0.35f + kHudTransportDy;
        const float btnB = -0.43f + kHudControlsDy, btnT = -0.38f + kHudControlsDy;

        DrawHudBackdrop(layerView, hudMvp, pT, btnT);
        DrawHudTitle(layerView, hudMvp, hudPx, pT);

        DrawUIElement(layerView, hudMvp, kHudProgressL, kHudProgressR, pB, pT, 0.08f, 0.08f, 0.1f, 0.7f, 0);
        const float fillR = kHudProgressL + (kHudProgressR - kHudProgressL) * progress;
        if (fillR > kHudProgressL + 0.002f) {
            if (m_pendingPhotoSeekIndex >= 0) {
                DrawUIElement(layerView, hudMvp, kHudProgressL, fillR, pB, pT, 1.0f, 0.8f, 0.2f, 0.9f, 0);
            } else {
                DrawUIElement(layerView, hudMvp, kHudProgressL, fillR, pB, pT, 0.85f, 0.85f, 0.9f, 0.9f, 0);
            }
        }
        if (m_hudHoverProgress) {
            const float cx = kHudProgressL + (kHudProgressR - kHudProgressL) * m_hudHoverT;
            DrawUIElement(layerView, hudMvp, cx - 0.005f, cx + 0.005f, pB - 0.005f, pT + 0.005f, 1.f, 0.55f,
                           0.2f, 1.0f, 0);
        }

        const float tB = -0.42f + kHudControlsDy;
        const float tT = -0.39f + kHudControlsDy;
        const float wR = 1.0f, wG = 1.0f, wB = 1.0f;
        const int cur = (displayIdx >= 0) ? (displayIdx + 1) : 0;
        const int total = std::max(0, count);
        // Left = current index (1-based), right = folder total — same slots as video times.
        const float textMidY = (tB + tT) * 0.5f;
        const float glyphH = 0.030f;
        if (!DrawHudText(layerView, hudMvp, std::to_string(cur), hudPx, kHudProgressL, textMidY, glyphH, 0, wR, wG, wB,
                         1.0f)) {
            DrawUIElement(layerView, hudMvp, kHudProgressL, kHudProgressL + 0.10f, tB, tT, wR, wG, wB, 1.0f, 3, cur, 2);
        }
        if (!DrawHudText(layerView, hudMvp, std::to_string(total), hudPx, kHudProgressR, textMidY, glyphH, 2, wR, wG, wB,
                         1.0f)) {
            DrawUIElement(layerView, hudMvp, kHudProgressR - 0.10f, kHudProgressR, tB, tT, wR, wG, wB, 1.0f, 3, total, 2);
        }

        // Prev / Next only (no play/pause, slow-mo, or volume).
        const float prevL = -0.115f, prevR = -0.065f;
        const float nextL = 0.065f, nextR = 0.115f;
        {
            const float a = m_hasPrevVideo ? 1.0f : 0.28f;
            DrawUIElement(layerView, hudMvp, prevL, prevR, btnB, btnT, wR, wG, wB, a, 7);
            if (m_hudHoverPrev && m_hasPrevVideo) {
                DrawUIElement(layerView, hudMvp, prevL - 0.015f, prevR + 0.015f, btnB - 0.01f, btnT + 0.01f,
                              wR, wG, wB, 0.2f, 0);
            }
        }
        {
            const float a = m_hasNextVideo ? 1.0f : 0.28f;
            DrawUIElement(layerView, hudMvp, nextL, nextR, btnB, btnT, wR, wG, wB, a, 8);
            if (m_hudHoverNext && m_hasNextVideo) {
                DrawUIElement(layerView, hudMvp, nextL - 0.015f, nextR + 0.015f, btnB - 0.01f, btnT + 0.01f,
                              wR, wG, wB, 0.2f, 0);
            }
        }
        DrawMoreMenu(layerView, hudMvp, btnB, btnT);
    }

    /**
     * Pulsing red heart at the lower right while a hold-to-mark gesture is recording.
     * The outer echo is drawn first so the solid heart stays crisp. It is head-locked
     * every frame (not tied to the fixed HUD pose) so it never leaves the view if the
     * user looks around during a long mark.
     */
    void DrawShortMarkIndicator(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& vp) {
        if (!m_shortMarking) return;
        const auto now = std::chrono::steady_clock::now();
        const float t = std::chrono::duration<float>(now - m_shortMarkStartTime).count();
        const float pulse = 0.82f + 0.28f * (0.5f + 0.5f * std::sin(t * 10.f));
        const float hw = kShortMarkHeartHalf * pulse;
        const float hh = kShortMarkHeartHalf * pulse;

        const XrVector3f fwd = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, 0.f, -1.f});
        const XrVector3f right = QuatRotate(m_lastViewPose.orientation, XrVector3f{1.f, 0.f, 0.f});
        const XrVector3f down = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, -1.f, 0.f});
        const XrVector3f eye = m_lastViewPose.position;
        const XrVector3f pos = {
            eye.x + fwd.x * 1.0f + right.x * 0.42f + down.x * 0.48f,
            eye.y + fwd.y * 1.0f + right.y * 0.42f + down.y * 0.48f,
            eye.z + fwd.z * 1.0f + right.z * 0.42f + down.z * 0.48f};
        const XrVector3f scale = {1.f, 1.f, 1.f};
        XrMatrix4x4f model;
        XrMatrix4x4f_CreateTranslationRotationScale(&model, &pos, &m_lastViewPose.orientation, &scale);
        XrMatrix4x4f mvp;
        XrMatrix4x4f_Multiply(&mvp, &vp, &model);

        DrawUIElement(layerView, mvp, -hw * 1.7f, hw * 1.7f, -hh * 1.7f, hh * 1.7f, kShortRedR, kShortRedG, kShortRedB,
                      0.18f, 6, 0, 1);
        DrawUIElement(layerView, mvp, -hw, hw, -hh, hh, kShortRedR + 0.05f, 0.14f, 0.14f, 1.0f, 6, 0, 1);
    }

    void DrawPlaybackHud(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& vp) {
        if (!IsPlaybackHudVisible() || !m_hudMatrixValid) return;

        XrMatrix4x4f hudMvp;
        XrMatrix4x4f_Multiply(&hudMvp, &vp, &m_hudModelMatrix);

        // Favorite toast works in both video and still-photo browse.
        DrawFavoriteToast(layerView, hudMvp);
        DrawPlaybackHudControls(layerView, hudMvp);
        // Hold-to-mark feedback: head-locked lower-right heart; the full transport HUD
        // is replaced by the small scrub-style bar (see DrawScrubHint) while marking.
        DrawShortMarkIndicator(layerView, vp);
        // Modal delete prompt goes last so it covers the strip and the overflow menu.
        DrawDeleteConfirmDialog(layerView, hudMvp);
    }

    void DrawPlaybackHudControls(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& hudMvp) {
        if (m_photoMode) {
            DrawPhotoPlaybackHud(layerView, hudMvp);
            return;
        }
        if (!m_player) return;
        RefreshHudShorts();
        RefreshHudTitle(false);
        // Stick scrub uses the small hint instead of this bar and the transport buttons.
        if (IsScrubHintVisible()) return;

        const int64_t dur = m_player->getDurationUs();
        
        // 如果正在摇杆快进/快退，显示目标进度；否则显示当前播放进度
        const int64_t pos = m_pendingSeekTargetUs >= 0 ? m_pendingSeekTargetUs : m_player->getPositionUs();
        
        float progress = 0.f;
        if (dur > 0) {
            progress = std::max(0.f, std::min(1.f, (float)((double)pos / (double)dur)));
        }

        const HudPixelScale hudPx = HudPixelScaleFor(layerView, 1.5f, 1.5f);
        const float pB = -0.37f + kHudTransportDy;
        const float pT = -0.35f + kHudTransportDy;
        const float btnB = -0.43f + kHudControlsDy, btnT = -0.38f + kHudControlsDy;

        // Translucent plate under the whole strip: keeps white glyphs readable on bright video.
        DrawHudBackdrop(layerView, hudMvp, pT, btnT);
        DrawHudTitle(layerView, hudMvp, hudPx, pT);

        // Progress track + fill
        DrawUIElement(layerView, hudMvp, kHudProgressL, kHudProgressR, pB, pT, 0.08f, 0.08f, 0.1f, 0.7f, 0);
        const float fillR = kHudProgressL + (kHudProgressR - kHudProgressL) * progress;
        if (fillR > kHudProgressL + 0.002f) {
            // 如果是正在调整的预跳转进度，显示为不同的颜色（比如偏黄色），提示用户
            if (m_pendingSeekTargetUs >= 0) {
                DrawUIElement(layerView, hudMvp, kHudProgressL, fillR, pB, pT, 1.0f, 0.8f, 0.2f, 0.9f, 0);
            } else {
                DrawUIElement(layerView, hudMvp, kHudProgressL, fillR, pB, pT, 0.85f, 0.85f, 0.9f, 0.9f, 0);
            }
        }
        // Curated clip ranges in red, plus the range currently being marked.
        if (dur > 0) {
            const float span = kHudProgressR - kHudProgressL;
            for (const auto& r : m_hudShorts) {
                float a = (float)((double)r.first / (double)dur);
                float b = (float)((double)r.second / (double)dur);
                a = std::max(0.f, std::min(1.f, a));
                b = std::max(0.f, std::min(1.f, b));
                if (b <= a + 0.0005f) continue;
                DrawUIElement(layerView, hudMvp, kHudProgressL + span * a, kHudProgressL + span * b, pB, pT,
                              kShortRedR, kShortRedG, kShortRedB, kShortRedAlpha, 0);
            }
            if (m_shortMarking && m_shortMarkCurrentUs > m_shortMarkStartUs) {
                float a = (float)((double)m_shortMarkStartUs / (double)dur);
                float b = (float)((double)m_shortMarkCurrentUs / (double)dur);
                a = std::max(0.f, std::min(1.f, a));
                b = std::max(0.f, std::min(1.f, b));
                if (b > a + 0.0005f) {
                    DrawUIElement(layerView, hudMvp, kHudProgressL + span * a, kHudProgressL + span * b, pB, pT,
                                  kShortRedR, kShortRedG, kShortRedB, kShortMarkRedAlpha, 0);
                }
            }
        }
        // Hover / aim highlight on progress
        if (m_hudHoverProgress) {
            const float cx = kHudProgressL + (kHudProgressR - kHudProgressL) * m_hudHoverT;
            DrawUIElement(layerView, hudMvp, cx - 0.005f, cx + 0.005f, pB - 0.005f, pT + 0.005f, 1.f, 0.55f,
                           0.2f, 1.0f, 0);
        }

        // Text Time and Play/Pause button (below progress; extra gap via kHudControlsDy)
        const float tB = -0.42f + kHudControlsDy;
        const float tT = -0.39f + kHudControlsDy;
        
        int secPos = (int)(pos / 1000000);
        int secDur = (int)(dur / 1000000);
        int timeFmt = (secDur >= 3600) ? 1 : 0; // 1 for HH:MM:SS, 0 for MM:SS
        
        // Controls below progress bar: unified white
        const float wR = 1.0f, wG = 1.0f, wB = 1.0f;

        // Left / right time — real font glyphs, rasterized at this eye buffer's pixel size.
        const float textMidY = (tB + tT) * 0.5f;
        const float glyphH = 0.030f;
        const bool hms = (timeFmt == 1);
        if (!DrawHudText(layerView, hudMvp, HudTextClock(secPos, hms), hudPx, kHudProgressL, textMidY, glyphH, 0, wR, wG,
                         wB, 1.0f)) {
            DrawUIElement(layerView, hudMvp, kHudProgressL, kHudProgressL + 0.10f, tB, tT, wR, wG, wB, 1.0f, 3, secPos,
                          timeFmt);
        }
        if (!DrawHudText(layerView, hudMvp, HudTextClock(secDur, hms), hudPx, kHudProgressR, textMidY, glyphH, 2, wR, wG,
                         wB, 1.0f)) {
            DrawUIElement(layerView, hudMvp, kHudProgressR - 0.10f, kHudProgressR, tB, tT, wR, wG, wB, 1.0f, 3, secDur,
                          timeFmt);
        }

        EnsureAdjacentAvailability();

        // Prev | Play/Pause | Next  (slow-mo further right)
        const float prevL = -0.115f, prevR = -0.065f;
        const float nextL = 0.065f, nextR = 0.115f;

        {
            const float a = m_hasPrevVideo ? 1.0f : 0.28f;
            DrawUIElement(layerView, hudMvp, prevL, prevR, btnB, btnT, wR, wG, wB, a, 7);
            if (m_hudHoverPrev && m_hasPrevVideo) {
                DrawUIElement(layerView, hudMvp, prevL - 0.015f, prevR + 0.015f, btnB - 0.01f, btnT + 0.01f,
                              wR, wG, wB, 0.2f, 0);
            }
        }

        bool isPaused = m_player->isPaused();
        int btnMode = isPaused ? 1 : 2;
        DrawUIElement(layerView, hudMvp, -0.025f, 0.025f, btnB, btnT, wR, wG, wB, 1.0f, btnMode);

        // Play-mode toggle: repeat glyph with a "1" = loop this video / clip; plain
        // repeat glyph = auto-play the next one. One square button, tap to flip.
        {
            const float iconCx = (kHudPlayModeL + kHudPlayModeR) * 0.5f;
            const float iconHalf = (kHudPlayModeR - kHudPlayModeL) * 0.5f;
            const float iconCy = (btnB + btnT) * 0.5f;
            if (m_hudHoverPlayMode) {
                DrawUIElement(layerView, hudMvp, kHudPlayModeL - 0.010f, kHudPlayModeR + 0.010f,
                              btnB - 0.008f, btnT + 0.008f, wR, wG, wB, 0.18f, 0);
            }
            DrawUIElement(layerView, hudMvp, iconCx - iconHalf, iconCx + iconHalf, iconCy - iconHalf,
                          iconCy + iconHalf, wR, wG, wB, 0.95f, 13, 0, m_playAutoNext ? 0 : 1);
        }
        if (m_hudHoverPlayPause) {
            DrawUIElement(layerView, hudMvp, -0.04f, 0.04f, -0.44f + kHudControlsDy, -0.37f + kHudControlsDy, wR, wG, wB, 0.2f, 0);
        }

        {
            const float a = m_hasNextVideo ? 1.0f : 0.28f;
            DrawUIElement(layerView, hudMvp, nextL, nextR, btnB, btnT, wR, wG, wB, a, 8);
            if (m_hudHoverNext && m_hasNextVideo) {
                DrawUIElement(layerView, hudMvp, nextL - 0.015f, nextR + 0.015f, btnB - 0.01f, btnT + 0.01f,
                              wR, wG, wB, 0.2f, 0);
            }
        }

        // Slow-mo toggle (0.2x): white; on = full opacity + light backdrop
        const bool slowOn = m_player->isSlowMotion();
        const float slowMidX = 0.18f;
        const float slowMidY = -0.405f + kHudControlsDy;
        const float slowGlyphH = 0.021f;
        if (slowOn) {
            DrawUIElement(layerView, hudMvp, 0.145f, 0.215f, -0.422f + kHudControlsDy, -0.388f + kHudControlsDy, wR, wG, wB, 0.25f, 0);
        }
        if (!DrawHudText(layerView, hudMvp, "0.2x", hudPx, slowMidX, slowMidY, slowGlyphH, 1, wR, wG, wB,
                         slowOn ? 1.0f : 0.55f)) {
            DrawUIElement(layerView, hudMvp, 0.15f, 0.21f, -0.42f + kHudControlsDy, -0.39f + kHudControlsDy, wR, wG, wB,
                          slowOn ? 1.0f : 0.55f, 5);
        }
        if (m_hudHoverSlow) {
            DrawUIElement(layerView, hudMvp, 0.14f, 0.22f, -0.425f + kHudControlsDy, -0.385f + kHudControlsDy, wR, wG, wB, 0.2f, 0);
        }

        // Volume button sits just to the right of slow-mo. Click opens a short vertical slider.
        // It drives the headset's media volume, so the headset's own volume keys stay in sync.
        const float volBtnL = 0.235f, volBtnR = 0.295f;
        const float vol = std::max(0.f, std::min(1.f, ReadVolumeForHud()));
        const int volPct = (int)std::lround(vol * 100.f);
        if (m_volumeSliderOpen || m_hudHoverVolume) {
            DrawUIElement(layerView, hudMvp, volBtnL - 0.006f, volBtnR + 0.006f, btnB - 0.006f, btnT + 0.006f, wR, wG, wB,
                          0.22f, 0);
        }
        DrawUIElement(layerView, hudMvp, volBtnL, volBtnR, btnB, btnT, wR, wG, wB, vol > 0.02f ? 0.95f : 0.5f, 9, volPct, 0);
        if (m_volumeSliderOpen) {
            const float sL = 0.252f, sR = 0.278f;
            const float sB = btnT + 0.012f;
            const float sT = sB + 0.13f;
            DrawUIElement(layerView, hudMvp, sL - 0.006f, sR + 0.006f, sB - 0.004f, sT + 0.004f, 0.02f, 0.02f, 0.03f, 0.45f, 0);
            DrawUIElement(layerView, hudMvp, sL, sR, sB, sT, 0.15f, 0.15f, 0.18f, 0.85f, 0);
            const float fillT = sB + (sT - sB) * vol;
            if (fillT > sB + 0.002f) {
                DrawUIElement(layerView, hudMvp, sL, sR, sB, fillT, 0.85f, 0.85f, 0.9f, 0.95f, 0);
            }
            if (m_volumeSliderHot) {
                const float cy = sB + (sT - sB) * m_hudHoverVolumeT;
                DrawUIElement(layerView, hudMvp, sL - 0.006f, sR + 0.006f, cy - 0.006f, cy + 0.006f, 1.f, 0.55f, 0.2f, 1.f, 0);
            }
        }

        DrawMoreMenu(layerView, hudMvp, btnB, btnT);
    }

    void DrawScrubHint(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& vp) {
        if (!IsScrubHintVisible()) return;

        const bool marking = m_shortMarking;
        const int64_t dur = m_player->getDurationUs();
        const int64_t pos = marking
            ? (m_shortMarkCurrentUs >= 0 ? m_shortMarkCurrentUs : m_player->getPositionUs())
            : (m_pendingSeekTargetUs >= 0 ? m_pendingSeekTargetUs : m_scrubHintPosUs);
        float progress = 0.f;
        if (dur > 0 && pos >= 0) {
            progress = std::max(0.f, std::min(1.f, (float)((double)pos / (double)dur)));
        }

        float hintAlpha = 1.f;
        if (!marking && m_seekingHand < 0) {
            const float left = std::chrono::duration<float>(m_scrubHintUntil - std::chrono::steady_clock::now()).count();
            if (left < 0.4f) hintAlpha = std::max(0.f, left / 0.4f);
        }
        if (hintAlpha <= 0.01f) return;

        // Head-locked, low in the view (~30° below center).
        // OSV bakes this strip onto the opaque eye image, so 0.34 and partial alpha stay readable.
        // SBS ERP (local file and SMB) draws it on a transparent layer: the same alpha is blended
        // again by the compositor and the strip looks small and washed out. SMB can miss the
        // Android-surface flag and would otherwise keep the faint strip. Use the local SBS look
        // for every SBS ERP.
        const bool overlay = m_videoFromCompositor ||
                             (m_options && m_options->VideoMode == "SBS-ERP-VR180");
        XrVector3f fwd = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, 0.f, -1.f});
        XrVector3f down = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, -1.f, 0.f});
        XrVector3f eye = m_lastViewPose.position;
        XrVector3f hudPos = {
            eye.x + fwd.x * 1.40f + down.x * 0.80f,
            eye.y + fwd.y * 1.40f + down.y * 0.80f,
            eye.z + fwd.z * 1.40f + down.z * 0.80f};
        const float strip = overlay ? 0.46f : 0.34f;
        XrVector3f scale = {strip, strip, 1.0f};
        XrMatrix4x4f model;
        XrMatrix4x4f_CreateTranslationRotationScale(&model, &hudPos, &m_lastViewPose.orientation, &scale);
        XrMatrix4x4f mvp;
        XrMatrix4x4f_Multiply(&mvp, &vp, &model);

        const int secPos = (int)((pos > 0 ? pos : 0) / 1000000);
        const int secDur = (int)((dur > 0 ? dur : 0) / 1000000);
        const int timeFmt = (secDur >= 3600) ? 1 : 0;
        const int chars = (timeFmt == 1) ? 8 : 5;
        // Glyph height in local units (the 7-segment strip used 5 units of this).
        const float textH = overlay ? 0.088f : 0.078f;
        const HudPixelScale px = HudPixelScaleFor(layerView, strip, 1.40f);
        // Lay out from a zero-padded template: tabular digits keep the strip from
        // jittering as the current time gains or loses a digit.
        const std::string clockTemplate = (timeFmt == 1) ? "00:00:00" : "00:00";
        float textW = MeasureHudTextWidth(clockTemplate, px, textH);
        if (textW <= 0.f) textW = textH * (float)(chars * 3 + (chars - 1)) / 5.f;  // 7-seg fallback
        const float barW = 0.40f;
        const float barH = overlay ? 0.036f : 0.028f;
        const float gap = 0.028f;
        const float total = textW + gap + barW + gap + textW;
        const float left = -total * 0.5f;
        const float textB = -textH * 0.5f;
        const float textT = textH * 0.5f;
        const float barL = left + textW + gap;
        const float barR = barL + barW;
        const float right = barR + gap;

        const float plateA = (overlay ? 0.62f : 0.22f) * hintAlpha;
        const float textA = (overlay ? 0.82f : 0.72f) * hintAlpha;
        const float trackA = (overlay ? 0.38f : 0.22f) * hintAlpha;
        const float fillA = (overlay ? 0.82f : 0.78f) * hintAlpha;
        DrawUIElement(layerView, mvp, left - 0.03f, right + textW + 0.03f, textB - 0.012f, textT + 0.012f,
                      0.f, 0.f, 0.f, plateA, 0);
        if (!DrawHudText(layerView, mvp, HudTextClock(secPos, timeFmt == 1), px, left, 0.f, textH, 0, 1.f, 1.f,
                         1.f, textA)) {
            DrawUIElement(layerView, mvp, left, left + textW, textB, textT, 1.f, 1.f, 1.f, textA, 3, secPos, timeFmt);
        }
        DrawUIElement(layerView, mvp, barL, barR, -barH * 0.5f, barH * 0.5f, 1.f, 1.f, 1.f, trackA, 0);
        const float fillR = barL + barW * progress;
        if (fillR > barL + 0.004f) {
            DrawUIElement(layerView, mvp, barL, fillR, -barH * 0.5f, barH * 0.5f, 1.f, 1.f, 1.f, fillA, 0);
        }
        // Same red clip ranges as the full HUD: during hold-to-mark this small bar is
        // the only progress display, so it must show which parts are curated shorts.
        if (dur > 0) {
            const float redA = kShortRedAlpha * hintAlpha;
            for (const auto& r : m_hudShorts) {
                float a = (float)((double)r.first / (double)dur);
                float b = (float)((double)r.second / (double)dur);
                a = std::max(0.f, std::min(1.f, a));
                b = std::max(0.f, std::min(1.f, b));
                if (b <= a + 0.0005f) continue;
                DrawUIElement(layerView, mvp, barL + barW * a, barL + barW * b, -barH * 0.5f, barH * 0.5f,
                              kShortRedR, kShortRedG, kShortRedB, redA, 0);
            }
            if (marking && m_shortMarkCurrentUs > m_shortMarkStartUs) {
                float a = (float)((double)m_shortMarkStartUs / (double)dur);
                float b = (float)((double)m_shortMarkCurrentUs / (double)dur);
                a = std::max(0.f, std::min(1.f, a));
                b = std::max(0.f, std::min(1.f, b));
                if (b > a + 0.0005f) {
                    DrawUIElement(layerView, mvp, barL + barW * a, barL + barW * b, -barH * 0.5f, barH * 0.5f,
                                  kShortRedR, kShortRedG, kShortRedB, kShortMarkRedAlpha * hintAlpha, 0);
                }
            }
        }
        if (!DrawHudText(layerView, mvp, HudTextClock(secDur, timeFmt == 1), px, right + textW, 0.f, textH, 2,
                         1.f, 1.f, 1.f, textA)) {
            DrawUIElement(layerView, mvp, right, right + textW, textB, textT, 1.f, 1.f, 1.f, textA, 3, secDur, timeFmt);
        }
    }

    bool ToggleFavoriteViaJni(bool& outFavorite) {
        outFavorite = false;
        if (!m_options || !m_options->Activity) return false;
        JNIEnv* env = GetJniEnv();
        if (!env) return false;
        if (!m_toggleFavoriteMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return false;
            m_toggleFavoriteMid = env->GetMethodID(cls, "toggleFavorite", "()Z");
            env->DeleteLocalRef(cls);
            if (!m_toggleFavoriteMid) return false;
        }
        jboolean fav = env->CallBooleanMethod(m_options->Activity, m_toggleFavoriteMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        outFavorite = fav == JNI_TRUE;
        return true;
    }

    void RefreshPhotoQueueInfo() {
        m_photoIndex = -1;
        m_photoCount = 0;
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return;
        if (!m_getPlayQueueIndexMid) m_getPlayQueueIndexMid = env->GetMethodID(cls, "getPlayQueueIndex", "()I");
        if (!m_getPlayQueueSizeMid) m_getPlayQueueSizeMid = env->GetMethodID(cls, "getPlayQueueSize", "()I");
        if (m_getPlayQueueIndexMid) {
            m_photoIndex = (int)env->CallIntMethod(m_options->Activity, m_getPlayQueueIndexMid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                m_photoIndex = -1;
            }
        }
        if (m_getPlayQueueSizeMid) {
            m_photoCount = (int)env->CallIntMethod(m_options->Activity, m_getPlayQueueSizeMid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                m_photoCount = 0;
            }
        }
        env->DeleteLocalRef(cls);
    }

    void EnsureAdjacentAvailability() {
        // Photo browse changes index in-session; always re-query.
        if (m_photoMode) m_adjacentAvailCached = false;
        if (m_adjacentAvailCached) return;
        m_hasPrevVideo = false;
        m_hasNextVideo = false;
        if (!m_options || !m_options->Activity) {
            m_adjacentAvailCached = true;
            return;
        }
        JNIEnv* env = GetJniEnv();
        if (!env) {
            m_adjacentAvailCached = true;
            return;
        }
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) {
            m_adjacentAvailCached = true;
            return;
        }
        if (!m_hasPrevMid) m_hasPrevMid = env->GetMethodID(cls, "hasPrevVideo", "()Z");
        if (!m_hasNextMid) m_hasNextMid = env->GetMethodID(cls, "hasNextVideo", "()Z");
        if (m_hasPrevMid) {
            m_hasPrevVideo = env->CallBooleanMethod(m_options->Activity, m_hasPrevMid) == JNI_TRUE;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                m_hasPrevVideo = false;
            }
        }
        if (m_hasNextMid) {
            m_hasNextVideo = env->CallBooleanMethod(m_options->Activity, m_hasNextMid) == JNI_TRUE;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                m_hasNextVideo = false;
            }
        }
        env->DeleteLocalRef(cls);
        m_adjacentAvailCached = true;
    }

    bool RequestPlayAdjacentViaJni(int delta) {
        if (!m_options || !m_options->Activity) return false;
        JNIEnv* env = GetJniEnv();
        if (!env) return false;
        if (!m_requestPlayAdjacentMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return false;
            m_requestPlayAdjacentMid = env->GetMethodID(cls, "requestPlayAdjacent", "(I)Z");
            env->DeleteLocalRef(cls);
            if (!m_requestPlayAdjacentMid) return false;
        }
        jboolean ok = env->CallBooleanMethod(m_options->Activity, m_requestPlayAdjacentMid, (jint)delta);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return ok == JNI_TRUE;
    }

    /**
     * Shorts feed loop: advance the Java clip index (wrapping) and read the next range.
     * Returns false when there is no clip queue. When the next clip lives in another
     * source file, Java has already flagged {@code pendingShortLoopNext} for the
     * launcher; the caller must then exit playback.
     */
    bool AdvanceShortClipViaJni(int64_t& startUs, int64_t& endUs, bool& sameFile) {
        if (!m_options || !m_options->Activity) return false;
        JNIEnv* env = GetJniEnv();
        if (!env) return false;
        if (!m_advanceShortLoopMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return false;
            m_advanceShortLoopMid = env->GetMethodID(cls, "advanceShortClipForLoop", "()[J");
            env->DeleteLocalRef(cls);
            if (!m_advanceShortLoopMid) return false;
        }
        jlongArray arr = (jlongArray)env->CallObjectMethod(m_options->Activity, m_advanceShortLoopMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        if (!arr) return false;
        bool ok = false;
        if (env->GetArrayLength(arr) >= 4) {
            jlong v[4] = {0, 0, 0, 0};
            env->GetLongArrayRegion(arr, 0, 4, v);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else {
                startUs = (int64_t)v[0];
                endUs = (int64_t)v[1];
                sameFile = v[2] != 0;
                ok = true;
            }
        }
        env->DeleteLocalRef(arr);
        return ok;
    }

    /** Persist the HUD 循环 / 连播 toggle through VrActivity (VideoPrefs, global). */
    void SetPlayAutoNextViaJni(bool autoNext) {
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        if (!m_setPlayAutoNextMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return;
            m_setPlayAutoNextMid = env->GetMethodID(cls, "setPlayAutoNext", "(Z)V");
            env->DeleteLocalRef(cls);
            if (!m_setPlayAutoNextMid) return;
        }
        env->CallVoidMethod(m_options->Activity, m_setPlayAutoNextMid,
                            autoNext ? JNI_TRUE : JNI_FALSE);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    bool ConsumeExitPlaybackRequest() override {
        const bool v = m_wantsExitPlayback;
        m_wantsExitPlayback = false;
        return v;
    }

    /** ≈2:1 packed still → SBS ERP; otherwise flat panel (matches Mp4Probe JPEG rule). */
    static bool IsApproxSbsErpAspect(int w, int h) {
        if (w < 16 || h < 16) return false;
        const float ratio = w / (float)h;
        return ratio >= 1.85f && ratio <= 2.20f;
    }

    void ReclassifyVideoModeBySize(int width, int height) override {
        if (!m_options || width < 16 || height < 16) return;
        // Dual-fisheye .osv is identified by djmd / path — do not override from aspect.
        if (m_options->VideoMode == "190-FISHEYE") return;

        std::string want;
        // Match Mp4Probe: exact 2× or slight crop/pad around TB dual-fisheye.
        const bool exactTb = (height == width * 2);
        const float tbRatio = width > 0 ? (height / (float)width) : 0.f;
        const bool approxTb = exactTb || (tbRatio >= 1.90f && tbRatio <= 2.10f);
        if (approxTb) {
            want = "200-FISHEYE-TB";
        } else if (IsApproxSbsErpAspect(width, height)) {
            want = "SBS-ERP-VR180";
        } else {
            want = "2D";
        }
        // Allow correcting a false TB tag (kfix left on Kandao "Output" SBS packs).
        if (m_options->VideoMode == "200-FISHEYE-TB" && want == "200-FISHEYE-TB") return;
        if (m_options->VideoMode == "200-FISHEYE-TB" && want != "SBS-ERP-VR180") {
            // Odd size while tagged TB — keep TB (probe had kfix, decoder size quirky).
            return;
        }
        if (m_options->VideoMode == want) return;
        Log::Write(Log::Level::Info,
                   Fmt("reclassify VideoMode %s → %s from coded size %dx%d",
                       m_options->VideoMode.c_str(), want.c_str(), width, height));
        m_options->VideoMode = want;
        if (want == "SBS-ERP-VR180" || want == "200-FISHEYE-TB" || want == "2D") {
            m_colorMode = 0;
            m_contrast = 1.f;
            m_saturation = 1.f;
            m_exposure = 1.f;
            m_gamma = 1.f;
        }
        ApplyVideoModeGeometry(width, height);
    }

    /**
     * Upload VBO/EBO for the current {@code m_options->VideoMode}.
     * Optional still pixel size tunes the 2D panel aspect when browsing photos.
     */
    void ApplyVideoModeGeometry(int stillW, int stillH) {
        if (!m_options || m_meshVbo == 0 || m_meshEbo == 0) return;
        glBindVertexArray(m_vao);
        glBindBuffer(GL_ARRAY_BUFFER, m_meshVbo);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, m_meshEbo);
        glEnableVertexAttribArray(m_apos);
        glEnableVertexAttribArray(m_atex);

        if (m_options->VideoMode == "190-FISHEYE" || m_options->VideoMode == "200-FISHEYE-TB") {
            m_pose = Translation({0.f, 0.f, 0.0f});
            m_scale = XrVector3f{1.0f, 1.0f, 1.0f};
            m_disdance = 0.0f;
            calculateFisheyeAttribute(m_options->VideoMode == "200-FISHEYE-TB" ? kQ3uFisheyeFovDeg : kOsvFisheyeFovDeg);
            glBufferData(GL_ARRAY_BUFFER, m_vertexCoordData.size() * sizeof(float), m_vertexCoordData.data(), GL_STATIC_DRAW);
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, m_indices.size() * sizeof(GLuint), m_indices.data(), GL_STATIC_DRAW);
            glVertexAttribPointer(m_apos, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)0);
            glVertexAttribPointer(m_atex, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)(3 * sizeof(float)));
        } else if (m_options->VideoMode == "SBS-ERP-VR180") {
            m_pose = Translation({0.f, 0.f, 0.0f});
            m_scale = XrVector3f{1.0f, 1.0f, 1.0f};
            m_disdance = 0.0f;
            calculateErpVr180Attribute();
            glBufferData(GL_ARRAY_BUFFER, m_vertexCoordData.size() * sizeof(float), m_vertexCoordData.data(), GL_STATIC_DRAW);
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, m_indices.size() * sizeof(GLuint), m_indices.data(), GL_STATIC_DRAW);
            glVertexAttribPointer(m_apos, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)0);
            glVertexAttribPointer(m_atex, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)(3 * sizeof(float)));
        } else if (m_options->VideoMode == "3D-SBS" || m_options->VideoMode == "3D-OU") {
            m_pose = Translation({0.f, 0.f, -3.0f});
            XrVector3f scale{1.8, 1.0, 1.0};
            m_scale = scale;
            if (m_options->VideoMode == "3D-SBS") {
                glBufferData(GL_ARRAY_BUFFER, sizeof(VERTICES_COORD), VERTICES_COORD, GL_STATIC_DRAW);
            } else {
                glBufferData(GL_ARRAY_BUFFER, sizeof(VERTICES_COORD_OU), VERTICES_COORD_OU, GL_STATIC_DRAW);
            }
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(s_indices), s_indices, GL_STATIC_DRAW);
            glVertexAttribPointer(m_apos, 3, GL_FLOAT, GL_FALSE, 7 * sizeof(float), (void*)0);
            glVertexAttribPointer(m_atex, 2, GL_FLOAT, GL_FALSE, 7 * sizeof(float), (void*)(3 * sizeof(float)));
        } else if (m_options->VideoMode == "360") {
            m_pose = Translation({0.f, 0.f, 0.0f});
            m_scale = XrVector3f{1.0f, 1.0f, 1.0f};
            calculateAttribute();
            glBufferData(GL_ARRAY_BUFFER, m_vertexCoordData.size() * sizeof(float), m_vertexCoordData.data(), GL_STATIC_DRAW);
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, m_indices.size() * sizeof(GLuint), m_indices.data(), GL_STATIC_DRAW);
            glVertexAttribPointer(m_apos, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)0);
            glVertexAttribPointer(m_atex, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)(3 * sizeof(float)));
        } else if (m_options->VideoMode == "2D") {
            m_pose = Translation({0.f, 0.f, -3.0f});
            m_disdance = -3.0f;
            float aspect = 1.8f;
            if (stillW >= 16 && stillH >= 16) {
                aspect = stillW / (float)stillH;
                if (aspect < 0.5f) aspect = 0.5f;
                if (aspect > 2.5f) aspect = 2.5f;
            }
            m_scale = XrVector3f{aspect, 1.0f, 1.0f};
            Log::Write(Log::Level::Error, Fmt("VideoMode=2D flat panel aspect=%.2f", aspect));
            glBufferData(GL_ARRAY_BUFFER, sizeof(VERTICES_COORD_2D), VERTICES_COORD_2D, GL_STATIC_DRAW);
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(s_indices), s_indices, GL_STATIC_DRAW);
            glVertexAttribPointer(m_apos, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)0);
            glVertexAttribPointer(m_atex, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void*)(3 * sizeof(float)));
        } else {
            Log::Write(Log::Level::Error,
                       Fmt("unknown VideoMode=%s — no mesh", m_options->VideoMode.c_str()));
        }
    }

    void DrainStillUpload() {
        std::vector<uint8_t> rgba;
        int w = 0, h = 0;
        if (!TakePendingStillImage(rgba, w, h)) return;
        if (m_stillTex == 0) glGenTextures(1, &m_stillTex);
        glBindTexture(GL_TEXTURE_2D, m_stillTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
        m_stillReady = true;
        m_photoMode = true;
        // Switch SBS ERP hemisphere ↔ flat panel when browsing mixed JPEG folders.
        if (m_options) {
            const std::string want = IsApproxSbsErpAspect(w, h) ? "SBS-ERP-VR180" : "2D";
            if (m_options->VideoMode != want) {
                m_options->VideoMode = want;
                ApplyVideoModeGeometry(w, h);
            } else if (want == "2D") {
                ApplyVideoModeGeometry(w, h);  // refresh panel aspect
            }
        }
        Log::Write(Log::Level::Info,
                   Fmt("still photo %dx%d mode=%s", w, h,
                       m_options ? m_options->VideoMode.c_str() : "?"));
    }

    /** @return 0 stay (photo advanced), 1 exit VR, 2 SMB denied, 3 fail, 4 none */
    int DeleteCurrentMediaViaJni() {
        if (!m_options || !m_options->Activity) return 4;
        JNIEnv* env = GetJniEnv();
        if (!env) return 4;
        if (!m_deleteCurrentMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return 4;
            m_deleteCurrentMid = env->GetMethodID(cls, "deleteCurrentMedia", "()I");
            env->DeleteLocalRef(cls);
            if (!m_deleteCurrentMid) return 4;
        }
        jint rc = env->CallIntMethod(m_options->Activity, m_deleteCurrentMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 3;
        }
        return (int)rc;
    }

    void ShiftPhotoViaJni(int delta) {
        if (delta == 0) return;
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        if (!m_shiftPhotoMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return;
            m_shiftPhotoMid = env->GetMethodID(cls, "shiftPhoto", "(I)Z");
            env->DeleteLocalRef(cls);
            if (!m_shiftPhotoMid) return;
        }
        jboolean swap = env->CallBooleanMethod(m_options->Activity, m_shiftPhotoMid, (jint)delta);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        m_swapEyes = swap == JNI_TRUE;
        m_swapEyesLoaded = true;
        m_adjacentAvailCached = false;
        m_pendingPhotoSeekIndex = -1;
        RefreshPhotoQueueInfo();
    }

    /** Jump to absolute 0-based index in the photo play queue. */
    void JumpPhotoToIndex(int targetIndex) {
        RefreshPhotoQueueInfo();
        if (m_photoCount <= 0 || m_photoIndex < 0) return;
        if (targetIndex < 0) targetIndex = 0;
        if (targetIndex >= m_photoCount) targetIndex = m_photoCount - 1;
        const int delta = targetIndex - m_photoIndex;
        if (delta == 0) {
            m_pendingPhotoSeekIndex = -1;
            return;
        }
        m_pendingPhotoSeekIndex = targetIndex;
        ShiftPhotoViaJni(delta);
    }

    void EnsureSwapEyesLoaded() {
        if (m_swapEyesLoaded || !m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        jclass cls = env->GetObjectClass(m_options->Activity);
        if (!cls) return;
        jmethodID mid = env->GetMethodID(cls, "isSwapEyes", "()Z");
        env->DeleteLocalRef(cls);
        if (!mid) return;
        jboolean swap = env->CallBooleanMethod(m_options->Activity, mid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        m_swapEyes = swap == JNI_TRUE;
        m_swapEyesLoaded = true;
    }

    /**
     * Headset media volume 0..1 for the HUD. Polled at a low rate rather than per frame so
     * the number follows the headset's own volume keys, while a drag writes through
     * SetVolumeViaJni and updates the cache immediately.
     */
    float ReadVolumeForHud() {
        if (!m_options || !m_options->Activity) return m_hudVolume;
        const auto now = std::chrono::steady_clock::now();
        if (m_hudVolumeValid && now - m_hudVolumePollAt < std::chrono::milliseconds(250)) {
            return m_hudVolume;
        }
        JNIEnv* env = GetJniEnv();
        if (!env) return m_hudVolume;
        if (!m_getVolumeMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return m_hudVolume;
            m_getVolumeMid = env->GetMethodID(cls, "getPlaybackVolume", "()F");
            env->DeleteLocalRef(cls);
            if (!m_getVolumeMid) return m_hudVolume;
        }
        jfloat volume = env->CallFloatMethod(m_options->Activity, m_getVolumeMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return m_hudVolume;
        }
        m_hudVolume = std::max(0.f, std::min(1.f, (float)volume));
        m_hudVolumeValid = true;
        m_hudVolumePollAt = now;
        return m_hudVolume;
    }

    /**
     * Applies the HUD slider to the headset's media volume. Java returns the quantized
     * level it actually set, or a negative value when the system refused; only then do we
     * fall back to the in-app PCM gain.
     */
    void SetVolumeViaJni(float volume) {
        volume = std::max(0.f, std::min(1.f, volume));
        if (m_volumeSetValid && fabsf(volume - m_volumeSetValue) < 0.02f) return;
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        if (!m_setVolumeMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return;
            m_setVolumeMid = env->GetMethodID(cls, "setPlaybackVolume", "(F)F");
            env->DeleteLocalRef(cls);
            if (!m_setVolumeMid) return;
        }
        jfloat applied = env->CallFloatMethod(m_options->Activity, m_setVolumeMid, volume);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        const bool systemVolume = applied >= 0.f;
        if (m_player) m_player->setVolume(systemVolume ? 1.f : volume);
        m_hudVolume = systemVolume ? std::max(0.f, std::min(1.f, (float)applied)) : volume;
        m_hudVolumeValid = true;
        m_hudVolumePollAt = std::chrono::steady_clock::now();
        m_volumeSetValue = volume;
        m_volumeSetValid = true;
    }

    void SaveSwapEyesViaJni(bool swap) {
        if (!m_options || !m_options->Activity) return;
        JNIEnv* env = GetJniEnv();
        if (!env) return;
        if (!m_setSwapEyesMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return;
            m_setSwapEyesMid = env->GetMethodID(cls, "setSwapEyes", "(Z)V");
            env->DeleteLocalRef(cls);
            if (!m_setSwapEyesMid) return;
        }
        env->CallVoidMethod(m_options->Activity, m_setSwapEyesMid, swap ? JNI_TRUE : JNI_FALSE);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    bool QueryBuffering(float& outMBps) {
        outMBps = 0.f;
        if (!m_options || !m_options->Activity) return false;
        JNIEnv* env = GetJniEnv();
        if (!env) return false;
        if (!m_bufIsBufferingMid || !m_bufSpeedMid) {
            jclass cls = env->GetObjectClass(m_options->Activity);
            if (!cls) return false;
            m_bufIsBufferingMid = env->GetMethodID(cls, "isBuffering", "()Z");
            m_bufSpeedMid = env->GetMethodID(cls, "getBufferSpeedMBps", "()F");
            env->DeleteLocalRef(cls);
            if (!m_bufIsBufferingMid || !m_bufSpeedMid) return false;
        }
        jboolean buffering = env->CallBooleanMethod(m_options->Activity, m_bufIsBufferingMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        if (!buffering) return false;
        outMBps = env->CallFloatMethod(m_options->Activity, m_bufSpeedMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    }

    void DrawBufferSpeedOverlay(const XrCompositionLayerProjectionView& layerView, const XrMatrix4x4f& vp) {
        // Stick scrub should show only the same strip as local playback.
        if (IsScrubHintVisible()) return;
        float mbps = 0.f;
        if (!QueryBuffering(mbps)) return;

        // Head-locked, low in the view. Drop further when the main bar is already there.
        XrVector3f fwd = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, 0.f, -1.f});
        XrVector3f down = QuatRotate(m_lastViewPose.orientation, XrVector3f{0.f, -1.f, 0.f});
        XrVector3f pos = m_lastViewPose.position;
        const float downM = (IsPlaybackHudVisible() && !m_photoMode) ? 1.02f : 0.80f;
        XrVector3f hudPos = {
            pos.x + fwd.x * 1.40f + down.x * downM,
            pos.y + fwd.y * 1.40f + down.y * downM,
            pos.z + fwd.z * 1.40f + down.z * downM};
        XrVector3f scale = {0.3f, 0.3f, 1.0f};
        XrMatrix4x4f model;
        XrMatrix4x4f_CreateTranslationRotationScale(&model, &hudPos, &m_lastViewPose.orientation, &scale);
        XrMatrix4x4f mvp;
        XrMatrix4x4f_Multiply(&mvp, &vp, &model);

        int speedX10 = (int)std::lround(std::max(0.f, mbps) * 10.f);
        if (speedX10 > 9999) speedX10 = 9999;

        // No backdrop — text only. Size follows the actual pixel footprint of this quad.
        char label[32];
        snprintf(label, sizeof(label), "%.1f MB/s", (float)speedX10 * 0.1f);
        const HudPixelScale px = HudPixelScaleFor(layerView, 0.3f, 1.40f);
        if (!DrawHudText(layerView, mvp, label, px, 0.f, 0.f, 0.085f, 1, 1.0f, 0.85f, 0.25f, 0.95f)) {
            DrawUIElement(layerView, mvp, -0.26f, 0.26f, -0.045f, 0.045f, 1.0f, 0.85f, 0.25f, 0.95f, 4, speedX10, 2);
        }
    }

    //------------------------------------------------------------------
    #define PI 3.1415926535
    #define RADIAN(x) ((x) * PI / 180)
    // Front hemisphere, equirect UV 0..1. SBS halves are applied with uUvScale/Offset.
    void calculateErpVr180Attribute() {
        m_vertexCoordData.clear();
        m_indices.clear();
        m_vertexCount = 0;
        const float radius = 12.0f;
        m_radius = radius;
        const float span = 2.0f;
        const int hSteps = (int)(180.0f / span);
        const int vSteps = (int)(180.0f / span);
        for (int iv = 0; iv <= vSteps; iv++) {
            float vAngle = iv * span;
            if (vAngle > 180.f) vAngle = 180.f;
            for (int ih = 0; ih <= hSteps; ih++) {
                float hAngle = 90.f + ih * span;
                if (hAngle > 270.f) hAngle = 270.f;
                float x = radius * sinf(RADIAN(vAngle)) * sinf(RADIAN(hAngle));
                float y = radius * cosf(RADIAN(vAngle));
                float z = radius * sinf(RADIAN(vAngle)) * cosf(RADIAN(hAngle));
                // h=270 (viewer left) → u=0, h=90 (viewer right) → u=1. v=0 is the top.
                float u = 1.f - (hAngle - 90.f) / 180.f;
                float v = 1.f - vAngle / 180.f;
                m_vertexCoordData.push_back(x);
                m_vertexCoordData.push_back(y);
                m_vertexCoordData.push_back(z);
                m_vertexCoordData.push_back(u);
                m_vertexCoordData.push_back(v);
                m_vertexCount++;
            }
        }
        const int stride = hSteps + 1;
        for (int iv = 0; iv < vSteps; iv++) {
            for (int ih = 0; ih < hSteps; ih++) {
                int i0 = iv * stride + ih;
                int i1 = i0 + 1;
                int i2 = i0 + stride;
                int i3 = i2 + 1;
                m_indices.push_back(i3);
                m_indices.push_back(i2);
                m_indices.push_back(i0);
                m_indices.push_back(i3);
                m_indices.push_back(i0);
                m_indices.push_back(i1);
            }
        }
    }

    void calculateAttribute() {
        m_vertexCount = 0;
        float angle_span = 1;
        int32_t index_width = 0;
        for (float vAngle = 0; vAngle <= 180; vAngle += angle_span) {      //vertical
            for (float hAngle = 0; hAngle <= 360; hAngle += angle_span) {
                float x = (float) m_radius * sin(RADIAN(vAngle)) * sin(RADIAN(hAngle));
                float y = (float) m_radius * cos(RADIAN(vAngle));
                float z = (float) m_radius * sin(RADIAN(vAngle)) * cos(RADIAN(hAngle));

                m_vertexCoordData.push_back(x);
                m_vertexCoordData.push_back(y);
                m_vertexCoordData.push_back(z);

                float textureCoords_x = 1 - hAngle / 360;
                float textureCoords_y = 1 - vAngle / 180;
                m_vertexCoordData.push_back(textureCoords_x);
                m_vertexCoordData.push_back(textureCoords_y);

                if (vAngle == angle_span && hAngle == 0) {
                    index_width = m_vertexCount;
                }
                if (vAngle > 0 && hAngle > 0) {
                    m_indices.push_back(m_vertexCount);
                    m_indices.push_back(m_vertexCount - index_width);
                    m_indices.push_back(m_vertexCount - index_width - 1);
                    m_indices.push_back(m_vertexCount);
                    m_indices.push_back(m_vertexCount - index_width - 1);
                    m_indices.push_back(m_vertexCount - 1);
                }
                m_vertexCount++;
            }
        }
        Log::Write(Log::Level::Error, Fmt("m_point:%d, m_vertexCount:%d, m_indicesCount:%d ", m_vertexCoordData.size(), m_vertexCount, m_indices.size()));
    }

    void calculateFisheyeAttribute(float fovDegrees = kOsvFisheyeFovDeg) {
        m_vertexCoordData.clear();
        m_indices.clear();
        m_vertexCount = 0;
        const float fov = fovDegrees > 1.f ? fovDegrees : kOsvFisheyeFovDeg;
        const float halfFov = fov * 0.5f;
        // The fisheye UV is computed per fragment from the interpolated eye ray, so
        // the mesh only has to cover the FOV: 2° cells still put every pixel within
        // ~0.5 source pixels of the analytic ray, while 1° wasted 68k triangles per
        // eye (the vertex/binning cost was ~25% of the whole video pass on Quest 3).
        const float angle_span = 2.0f;
        const float radius = 12.0f;
        m_radius = radius;

        const int rings = (int)(halfFov / angle_span) + 1;
        const int segs = (int)(360.0f / angle_span) + 1;
        for (int i = 0; i < rings; i++) {
            float thetaDeg = i * angle_span;
            if (thetaDeg > halfFov) thetaDeg = halfFov;
            float theta = RADIAN(thetaDeg);
            for (int j = 0; j < segs; j++) {
                float phi = RADIAN(j * angle_span);
                float x = radius * sin(theta) * cos(phi);
                float y = radius * sin(theta) * sin(phi);
                float z = -radius * cos(theta);

                float r = thetaDeg / halfFov;
                float u = 0.5f + 0.5f * r * (float)cos(phi);
                float v = 0.5f + 0.5f * r * (float)sin(phi);

                m_vertexCoordData.push_back(x);
                m_vertexCoordData.push_back(y);
                m_vertexCoordData.push_back(z);
                m_vertexCoordData.push_back(u);
                m_vertexCoordData.push_back(v);
                m_vertexCount++;
            }
        }
        for (int i = 1; i < rings; i++) {
            for (int j = 1; j < segs; j++) {
                GLuint i0 = (GLuint)((i - 1) * segs + (j - 1));
                GLuint i1 = (GLuint)((i - 1) * segs + j);
                GLuint i2 = (GLuint)(i * segs + (j - 1));
                GLuint i3 = (GLuint)(i * segs + j);
                m_indices.push_back(i0);
                m_indices.push_back(i2);
                m_indices.push_back(i1);
                m_indices.push_back(i1);
                m_indices.push_back(i2);
                m_indices.push_back(i3);
            }
        }
        Log::Write(Log::Level::Info, Fmt("fisheye mesh verts=%d idx=%d", m_vertexCount, (int)m_indices.size()));
    }

    bool ProjectAimToWorldHud(const XrPosef& aimPose, float& outX, float& outY) {
        if (!m_hudMatrixValid) return false;
        
        const XrVector3f aimFwd = QuatRotate(aimPose.orientation, XrVector3f{0.f, 0.f, -1.f});
        const XrVector3f planeNormal = QuatRotate(m_hudPose.orientation, XrVector3f{0.f, 0.f, -1.f});
        const float denom = aimFwd.x * planeNormal.x + aimFwd.y * planeNormal.y + aimFwd.z * planeNormal.z;
        
        if (fabsf(denom) < 1e-4f) return false;
        
        const XrVector3f w = VecSub(m_hudPose.position, aimPose.position);
        const float t = (w.x * planeNormal.x + w.y * planeNormal.y + w.z * planeNormal.z) / denom;
        if (t <= 0.05f || t > 5.0f) return false; // Hit is behind or too far
        
        XrVector3f hitWorld = {aimPose.position.x + aimFwd.x * t, aimPose.position.y + aimFwd.y * t, aimPose.position.z + aimFwd.z * t};
        
        // Convert to local space of the HUD quad
        XrVector3f localHit = QuatRotate(QuatConjugate(m_hudPose.orientation), VecSub(hitWorld, m_hudPose.position));
        
        // Since scale is 1.5, x and y are in meters. Map to [-1, 1]
        outX = localHit.x / 1.5f;
        outY = localHit.y / 1.5f;
        
        return (outX >= -1.0f && outX <= 1.0f && outY >= -1.0f && outY <= 1.0f);
    }

    void SetPlayer(CPlayer* player) override {
        m_player = player;
        m_hudTitle.clear();
        m_hudTitlePhotoIndex = -1;
        m_hudTitleRetryAt = {};
        m_hudShorts.clear();
        m_hudShortsRefreshAt = {};
        m_shortMarking = false;
        m_shortMarkHand = -1;
        m_shortMarkStartUs = -1;
        m_shortMarkCurrentUs = -1;
        m_shortDeleteConfirm = false;
        m_shortDeleteStartUs = -1;
        m_shortPlaybackEndUs = -1;
        m_shortPlaybackStartUs = -1;
        m_playAutoNext = false;
        m_autoNextRequested = false;
        m_shortRewindPending = false;
        // Shorts page passes a clip range with the start override; read it once here.
        if (player && m_options && m_options->Activity) {
            if (JNIEnv* env = GetJniEnv()) {
                jclass cls = env->GetObjectClass(m_options->Activity);
                if (cls) {
                    if (!m_getPlaybackEndUsMid) {
                        m_getPlaybackEndUsMid = env->GetMethodID(cls, "getPlaybackEndUs", "()J");
                    }
                    if (m_getPlaybackEndUsMid) {
                        jlong end = env->CallLongMethod(m_options->Activity, m_getPlaybackEndUsMid);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                        } else if (end > 0) {
                            m_shortPlaybackEndUs = (int64_t)end;
                            // A clip that ends exactly at EOS would be looped by the player
                            // before this check sees it; stop a frame earlier instead.
                            const int64_t dur = player->getDurationUs();
                            if (dur > 200000 && m_shortPlaybackEndUs >= dur) {
                                m_shortPlaybackEndUs = dur - 100000;
                            }
                        }
                    }
                    if (!m_getPlaybackStartUsMid) {
                        m_getPlaybackStartUsMid = env->GetMethodID(cls, "getPlaybackStartUs", "()J");
                    }
                    if (m_getPlaybackStartUsMid) {
                        jlong start = env->CallLongMethod(m_options->Activity, m_getPlaybackStartUsMid);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                        } else if (start >= 0) {
                            m_shortPlaybackStartUs = (int64_t)start;
                        }
                    }
                    if (!m_getPlayAutoNextMid) {
                        m_getPlayAutoNextMid = env->GetMethodID(cls, "getPlayAutoNext", "()Z");
                    }
                    if (m_getPlayAutoNextMid) {
                        jboolean autoNext = env->CallBooleanMethod(m_options->Activity, m_getPlayAutoNextMid);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                        } else {
                            m_playAutoNext = autoNext == JNI_TRUE;
                        }
                    }
                    env->DeleteLocalRef(cls);
                }
            }
        }
        if (m_shortPlaybackEndUs > 0) {
            Log::Write(Log::Level::Info,
                       Fmt("short clip range [%lld, %lld] autoNext=%d",
                           (long long)m_shortPlaybackStartUs, (long long)m_shortPlaybackEndUs,
                           m_playAutoNext ? 1 : 0));
        }
        for (int i = 0; i < 2; i++) {
            m_markHoldActive[i] = false;
            m_markHoldArmed[i] = false;
            m_markHoldStartUs[i] = -1;
            m_handOverControl[i] = false;
            m_progressPressMode[i] = 0;
            m_progressPressShortStart[i] = -1;
            m_progressPressLongFired[i] = false;
            m_pendingEmptyClick[i] = false;
        }
    }
    void SetPhotoMode(bool photo) override {
        m_photoMode = photo;
        m_moreMenuOpen = false;
        m_shortMarking = false;
        m_hudTitle.clear();
        m_hudTitlePhotoIndex = -1;
        m_hudTitleRetryAt = {};
        m_hudShorts.clear();
        m_hudShortsRefreshAt = {};
        m_shortPlaybackEndUs = -1;
        m_shortPlaybackStartUs = -1;
        m_shortRewindPending = false;
        for (int i = 0; i < 2; i++) {
            m_markHoldActive[i] = false;
            m_markHoldArmed[i] = false;
            m_progressPressMode[i] = 0;
            m_progressPressShortStart[i] = -1;
            m_progressPressLongFired[i] = false;
        }
        if (!photo) {
            m_stillReady = false;
            m_photoStickLatched = false;
            m_photoIndex = -1;
            m_photoCount = 0;
            m_pendingPhotoSeekIndex = -1;
            m_lastPhotoSeekIndex = -1;
        } else {
            m_adjacentAvailCached = false;
        }
    }

    void SetColorKnobs(int mode, float exposure, float contrast, float gamma, float saturation,
                       bool limitedExpand) override {
        mode = std::max(0, std::min(mode, 5));
        exposure = std::max(0.2f, std::min(3.0f, exposure));
        contrast = std::max(0.05f, std::min(3.0f, contrast));
        gamma = std::max(0.4f, std::min(2.2f, gamma));
        saturation = std::max(0.0f, std::min(3.0f, saturation));
        if (mode != m_colorMode || limitedExpand != m_limitedExpand || exposure != m_exposure || contrast != m_contrast ||
            gamma != m_gamma || saturation != m_saturation) {
            m_gradeSerial++;
        }
        m_colorMode = mode;
        m_exposure = exposure;
        m_contrast = contrast;
        m_gamma = gamma;
        m_saturation = saturation;
        m_limitedExpand = limitedExpand;
    }

    void GetColorKnobs(int& mode, float& exposure, float& contrast, float& gamma, float& saturation,
                       bool& limitedExpand) const override {
        mode = m_colorMode;
        exposure = m_exposure;
        contrast = m_contrast;
        gamma = m_gamma;
        saturation = m_saturation;
        limitedExpand = m_limitedExpand;
    }

    /**
     * Shorts page playback: at the selected clip's end either repeat that clip or step to
     * the next clip in the Shorts grid (HUD 连播). Both are in-session when
     * the next clip is in the same file; crossing files exits VR and lets the launcher
     * reopen the next clip. Ranges too short to loop fall back to pausing at the end.
     */
    void TickShortPlaybackEnd() {
        if (m_shortPlaybackEndUs <= 0 || !m_player || m_photoMode) return;
        const int64_t pos = m_player->getPositionUs();
        if (m_shortRewindPending) {
            if (pos >= m_shortPlaybackEndUs) return;  // rewind has not landed yet
            m_shortRewindPending = false;
        }
        if (pos < m_shortPlaybackEndUs) return;

        // 循环: repeat this clip from its own start.
        if (!m_playAutoNext && m_shortPlaybackStartUs >= 0
                && m_shortPlaybackEndUs - m_shortPlaybackStartUs >= kShortLoopMinRangeUs) {
            m_shortRewindPending = true;
            m_player->seekToUs(m_shortPlaybackStartUs);
            if (m_player->isPaused()) m_player->togglePause();
            Log::Write(Log::Level::Info,
                       Fmt("short loop repeat from %lld us (clip end %lld)",
                           (long long)m_shortPlaybackStartUs, (long long)m_shortPlaybackEndUs));
            return;
        }

        // 连播: advance through the clip list, wrapping after the last one.
        if (m_playAutoNext) {
            int64_t nextStart = 0;
            int64_t nextEnd = 0;
            bool sameFile = false;
            // Java skips ranges shorter than its MIN_SHORT_LOOP_US; keep a loose sanity
            // check so a bad array can never drive an endless rewind.
            if (AdvanceShortClipViaJni(nextStart, nextEnd, sameFile)
                    && nextEnd > nextStart) {
                // The clip index moved: prev/next availability changed.
                m_adjacentAvailCached = false;
                if (sameFile) {
                    m_shortPlaybackStartUs = nextStart;
                    m_shortPlaybackEndUs = nextEnd;
                    m_shortRewindPending = true;
                    m_player->seekToUs(nextStart);
                    if (m_player->isPaused()) m_player->togglePause();
                    Log::Write(Log::Level::Info,
                               Fmt("short loop next clip (same file) [%lld, %lld]",
                                   (long long)nextStart, (long long)nextEnd));
                    return;
                }
                // Another source file: the launcher reopens the clip Java advanced to.
                m_shortPlaybackEndUs = -1;
                m_shortRewindPending = false;
                m_wantsExitPlayback = true;
                Log::Write(Log::Level::Info, Fmt("%s",
                           "short loop next clip (other file), exiting playback"));
                return;
            }
            // No usable next clip: fall through to the old pause-at-end behavior.
        }

        const int64_t endUs = m_shortPlaybackEndUs;
        m_shortPlaybackEndUs = -1;
        m_shortRewindPending = false;
        m_player->seekToUs(endUs);
        if (!m_player->isPaused()) m_player->togglePause();
        ShowPlaybackHud(5.0f);
        Log::Write(Log::Level::Info,
                   Fmt("short playback reached end %lld us (pos %lld)", (long long)endUs, (long long)pos));
    }

    /**
     * 连播 mode for whole videos: shortly before EOS, hand playback over to the next file
     * in the folder queue instead of letting CPlayer loop to 0. Runs every frame, and at
     * most once per playback ({@link #m_autoNextRequested}). The last file in the folder
     * keeps looping (there is no next queue entry).
     */
    void TickAutoNext() {
        if (!m_playAutoNext || m_photoMode || !m_player || m_autoNextRequested) return;
        // Shorts clips have their own end handling (TickShortPlaybackEnd).
        if (m_shortPlaybackEndUs > 0) return;
        const int64_t dur = m_player->getDurationUs();
        if (dur <= kAutoNextLeadUs * 2) return;  // too short to tell "near the end"
        if (m_player->isPaused()) return;
        // Never hand off while the user is scrubbing: dragging the bar to the end (or
        // holding the stick forward) is not "the video finished".
        if (m_pendingSeekTargetUs >= 0) return;
        if (m_lastProgressSeekTimeValid &&
            std::chrono::duration<float>(std::chrono::steady_clock::now() - m_lastProgressSeekTime)
                    .count() < 2.0f) {
            return;
        }
        const int64_t pos = m_player->getPositionUs();
        if (pos < dur - kAutoNextLeadUs) return;
        EnsureAdjacentAvailability();
        if (!m_hasNextVideo) return;
        if (RequestPlayAdjacentViaJni(1)) {
            m_autoNextRequested = true;
            m_wantsExitPlayback = true;
            Log::Write(Log::Level::Info,
                       Fmt("auto-next at EOS pos=%lld dur=%lld", (long long)pos, (long long)dur));
        }
    }

    void UpdateHudInteraction(const XrPosef& viewPose, const XrFovf& fov, const XrPosef* aimPose, const bool* aimValid,
                              int aimCount) override {
        m_lastViewPose = viewPose;
        TickShortPlaybackEnd();
        TickAutoNext();
        const auto now = std::chrono::steady_clock::now();
        m_hudHoverProgress = false;
        m_hudHoverPlayPause = false;
        m_hudHoverPrev = false;
        m_hudHoverNext = false;
        m_hudHoverSlow = false;
        m_hudHoverVolume = false;
        m_hudHoverMore = false;
        m_hudHoverPlayMode = false;
        m_hudHoverDelete = false;
        m_hudHoverDeleteYes = false;
        m_hudHoverDeleteNo = false;
        m_volumeSliderHot = false;
        m_handOverControl[0] = false;
        m_handOverControl[1] = false;
        if (!IsPlaybackHudVisible()) {
            m_volumeSliderOpen = false;
            m_moreMenuOpen = false;
        }
        m_triggerHeld[0] = m_triggerHeldThisFrame[0];
        m_triggerHeld[1] = m_triggerHeldThisFrame[1];
        m_triggerHeldThisFrame[0] = false;
        m_triggerHeldThisFrame[1] = false;

        for (int i = 0; i < 2; i++) {
            if (i < aimCount && aimValid[i]) {
                m_lastAimPoses[i] = aimPose[i];
                m_lastAimValid[i] = true;
            } else {
                m_lastAimValid[i] = false;
            }
        }

        if ((!m_player && !m_photoMode) || !aimPose || !aimValid || aimCount <= 0) return;
        if (!IsPlaybackHudVisible()) {
            m_triggerPressedPending[0] = false;
            m_triggerPressedPending[1] = false;
            return;
        }

        EnsureAdjacentAvailability();
        if (m_photoMode) RefreshPhotoQueueInfo();

        // A trigger press belongs to the hand that squeezed it. Both rays still hover and
        // highlight, but only the pressing hand may click / drag a control: one shared
        // "pressed" flag let the right trigger click whatever the left controller happened
        // to point at (and vice versa).
        const bool pressed[2] = {m_triggerPressedPending[0], m_triggerPressedPending[1]};
        m_triggerPressedPending[0] = false;
        m_triggerPressedPending[1] = false;

        bool anyHitByPresser = false;

        for (int i = 0; i < aimCount; i++) {
            if (!aimValid[i]) continue;
            float hx = 0.f, hy = 0.f;
            if (!ProjectAimToWorldHud(aimPose[i], hx, hy)) continue;

            const bool handPressed = (i < 2) ? pressed[i] : false;
            const bool handHeld = (i < 2) ? m_triggerHeld[i] : false;
            bool pressedNow = handPressed;
            bool handHit = false;

            // Modal delete prompt: only Cancel / Delete react; everything else is
            // swallowed while the aim is over the panel. A click outside it cancels.
            if (m_deleteConfirmOpen) {
                const float dlgBtnB = kHudDialogBtnB;
                const float dlgBtnT = dlgBtnB + kHudDialogBtnH;
                const bool hitCancel = hx >= kHudDialogCancelL - kHudDialogHitPad &&
                                       hx <= kHudDialogCancelR + kHudDialogHitPad &&
                                       hy >= dlgBtnB - kHudDialogHitPad && hy <= dlgBtnT + kHudDialogHitPad;
                const bool hitDelete = hx >= kHudDialogDeleteL - kHudDialogHitPad &&
                                       hx <= kHudDialogDeleteR + kHudDialogHitPad &&
                                       hy >= dlgBtnB - kHudDialogHitPad && hy <= dlgBtnT + kHudDialogHitPad;
                const bool inPanel = hx >= kHudDialogL - kHudDialogPanelHitPad &&
                                     hx <= kHudDialogR + kHudDialogPanelHitPad &&
                                     hy >= kHudDialogB - kHudDialogPanelHitPad &&
                                     hy <= kHudDialogT + kHudDialogPanelHitPad;
                if (inPanel) handHit = true;
                if (hitCancel) {
                    m_hudHoverDeleteNo = true;
                    if (pressedNow) {
                        CloseDeleteConfirmDialog();
                        ShowPlaybackHud();
                        pressedNow = false;
                    }
                } else if (hitDelete) {
                    m_hudHoverDeleteYes = true;
                    if (pressedNow) {
                        const bool shortMode = m_shortDeleteConfirm;
                        const int64_t shortStartUs = m_shortDeleteStartUs;
                        CloseDeleteConfirmDialog();
                        if (shortMode) {
                            DeleteShortViaJni(shortStartUs);
                            RefreshHudShorts(true);
                        } else {
                            RunDeleteCurrentMedia();
                        }
                        ShowPlaybackHud();
                        pressedNow = false;
                    }
                }
                if (i < 2) m_handOverControl[i] = handHit;
                if (handPressed && handHit) anyHitByPresser = true;
                continue;
            }

            const float pB = -0.37f + kHudTransportDy;
            const float pT = -0.35f + kHudTransportDy;
            const float tB = -0.45f + kHudControlsDy;
            const float tT = -0.39f + kHudControlsDy;
            const float btnT = -0.38f + kHudControlsDy;

            bool hitTransport = false;

            // Play-mode toggle (repeat-one / repeat), video only, left end of the row.
            if (!m_photoMode && hx >= kHudPlayModeL - 0.012f && hx <= kHudPlayModeR + 0.012f
                    && hy >= tB && hy <= (tT + 0.02f)) {
                hitTransport = true;
                handHit = true;
                m_hudHoverPlayMode = true;
                if (pressedNow) {
                    m_playAutoNext = !m_playAutoNext;
                    SetPlayAutoNextViaJni(m_playAutoNext);
                    Log::Write(Log::Level::Info,
                               Fmt("HUD play mode -> %s", m_playAutoNext ? "auto-next" : "loop"));
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Previous (left of play/pause on video; same slot on photos)
            if (hx >= -0.13f && hx <= -0.055f && hy >= tB && hy <= (tT + 0.02f)) {
                hitTransport = true;
                handHit = true;
                m_hudHoverPrev = true;
                if (pressedNow && m_hasPrevVideo) {
                    m_moreMenuOpen = false;
                    if (m_photoMode) {
                        ShiftPhotoViaJni(-1);
                    } else if (RequestPlayAdjacentViaJni(-1)) {
                        m_wantsExitPlayback = true;
                    }
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Play/Pause (video only)
            if (!m_photoMode && !hitTransport && hx >= -0.06f && hx <= 0.06f && hy >= tB && hy <= (tT + 0.02f)) {
                hitTransport = true;
                handHit = true;
                m_hudHoverPlayPause = true;
                if (pressedNow) {
                    m_moreMenuOpen = false;
                    m_player->togglePause();
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Next
            if (!hitTransport && hx >= 0.055f && hx <= 0.13f && hy >= tB && hy <= (tT + 0.02f)) {
                hitTransport = true;
                handHit = true;
                m_hudHoverNext = true;
                if (pressedNow && m_hasNextVideo) {
                    m_moreMenuOpen = false;
                    if (m_photoMode) {
                        ShiftPhotoViaJni(1);
                    } else if (RequestPlayAdjacentViaJni(1)) {
                        m_wantsExitPlayback = true;
                    }
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Slow-mo 0.2x further right (video only)
            bool hitSlow = false;
            if (!m_photoMode && !hitTransport && hx >= 0.14f && hx <= 0.22f && hy >= tB && hy <= (tT + 0.02f)) {
                hitSlow = true;
                handHit = true;
                m_hudHoverSlow = true;
                if (pressedNow) {
                    m_moreMenuOpen = false;
                    m_player->toggleSlowMotion();
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Volume button, to the right of slow-mo. Opens a short vertical slider. (video only)
            bool hitVolume = false;
            const float volBtnL = 0.235f, volBtnR = 0.295f;
            const float sL = 0.252f, sR = 0.278f;
            const float sB = btnT + 0.012f;
            const float sT = sB + 0.13f;
            if (!m_photoMode && m_volumeSliderOpen && hx >= (sL - 0.02f) && hx <= (sR + 0.02f) && hy >= (sB - 0.01f) &&
                hy <= (sT + 0.02f)) {
                hitVolume = true;
                handHit = true;
                const float t = (hy - sB) / (sT - sB);
                m_volumeSliderHot = true;
                m_hudHoverVolumeT = std::max(0.f, std::min(1.f, t));
                if (!m_shortMarking && (pressedNow || handHeld)) {
                    const float v = m_hudHoverVolumeT;
                    SetVolumeViaJni(v);
                    ShowPlaybackHud();
                    if (pressedNow) pressedNow = false;
                }
            }
            if (!m_photoMode && !hitTransport && !hitSlow && !hitVolume && hx >= volBtnL - 0.01f && hx <= volBtnR + 0.01f &&
                hy >= tB && hy <= (tT + 0.02f)) {
                hitVolume = true;
                handHit = true;
                m_hudHoverVolume = true;
                if (pressedNow) {
                    m_volumeSliderOpen = !m_volumeSliderOpen;
                    m_moreMenuOpen = false;
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Overflow ⋮ + delete menu (after all other transport buttons)
            bool hitMore = false;
            bool hitDelete = false;
            float moreL = 0.f, moreR = 0.f;
            MoreButtonRect(moreL, moreR);
            float dL, dR, dB, dT;
            DeleteMenuRect(moreL, moreR, btnT, dL, dR, dB, dT);
            if (m_moreMenuOpen && hx >= dL - 0.01f && hx <= dR + 0.01f && hy >= dB - 0.01f && hy <= dT + 0.01f) {
                hitDelete = true;
                handHit = true;
                m_hudHoverDelete = true;
                if (pressedNow) {
                    // Do not delete yet: show the same confirmation the browser uses.
                    OpenDeleteConfirmDialog();
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }
            if (!hitTransport && !hitSlow && !hitVolume && !hitDelete && hx >= moreL - 0.01f && hx <= moreR + 0.01f &&
                hy >= tB && hy <= (tT + 0.02f)) {
                hitMore = true;
                handHit = true;
                m_hudHoverMore = true;
                if (pressedNow) {
                    m_moreMenuOpen = !m_moreMenuOpen;
                    if (m_moreMenuOpen) m_volumeSliderOpen = false;
                    ShowPlaybackHud();
                    pressedNow = false;
                }
            }

            // Progress bar (smaller downward pad so it does not eat into the button row)
            if (!hitTransport && !hitSlow && !hitVolume && !hitMore && !hitDelete && hx >= kHudProgressL &&
                hx <= kHudProgressR && hy >= (pB - 0.02f) && hy <= (pT + 0.04f)) {
                handHit = true;
                const float t = (hx - kHudProgressL) / (kHudProgressR - kHudProgressL);
                m_hudHoverProgress = true;
                m_hudHoverT = std::max(0.f, std::min(1.f, t));
                const int64_t durUs = (!m_photoMode && m_player) ? m_player->getDurationUs() : 0;
                // A press that lands on a saved (red) clip is held back: a short tap still
                // seeks, a long press opens the delete prompt for that clip.
                const int shortIdx = m_photoMode ? -1 : FindHudShortIndexAt(m_hudHoverT, durUs);
                if (pressedNow && !m_photoMode) {
                    m_progressPressMode[i] = shortIdx >= 0 ? 1 : 2;
                    m_progressPressT[i] = m_hudHoverT;
                    m_progressPressAt[i] = now;
                    m_progressPressShortStart[i] = shortIdx >= 0 ? m_hudShorts[(size_t)shortIdx].first : -1;
                    m_progressPressLongFired[i] = false;
                }
                if (!m_photoMode && m_progressPressMode[i] == 1) {
                    const int idxNow = FindHudShortIndexAt(m_hudHoverT, durUs);
                    const bool sameShort = idxNow >= 0 &&
                        m_hudShorts[(size_t)idxNow].first == m_progressPressShortStart[i];
                    const bool steady = sameShort && std::fabs(m_hudHoverT - m_progressPressT[i]) < 0.02f;
                    if (!steady) {
                        // Dragged along the bar: switch to normal scrubbing, do not delete.
                        m_progressPressMode[i] = 2;
                    } else if (handHeld && !m_progressPressLongFired[i] &&
                               std::chrono::duration<float>(now - m_progressPressAt[i]).count() >=
                                   kShortDeleteHoldSec) {
                        m_progressPressLongFired[i] = true;
                        OpenShortDeleteConfirmDialog(m_progressPressShortStart[i]);
                        ShowPlaybackHud();
                        pressedNow = false;
                    }
                }
                if (m_progressPressMode[i] != 1 && !m_shortMarking && (pressedNow || handHeld)) {
                    if (m_photoMode) {
                        if (m_photoCount > 0) {
                            int target = 0;
                            if (m_photoCount > 1) {
                                target = (int)std::lround((double)m_hudHoverT * (double)(m_photoCount - 1));
                            }
                            if (target < 0) target = 0;
                            if (target >= m_photoCount) target = m_photoCount - 1;
                            const bool movedEnough = m_lastPhotoSeekIndex < 0 || target != m_lastPhotoSeekIndex;
                            const bool cooledDown = !m_lastProgressSeekTimeValid ||
                                std::chrono::duration<float>(now - m_lastProgressSeekTime).count() > 0.18f;
                            if (pressedNow || (movedEnough && cooledDown)) {
                                m_pendingPhotoSeekIndex = target;
                                JumpPhotoToIndex(target);
                                m_lastPhotoSeekIndex = target;
                                m_lastProgressSeekTime = now;
                                m_lastProgressSeekTimeValid = true;
                            } else {
                                m_pendingPhotoSeekIndex = target;
                            }
                        }
                    } else {
                        if (durUs > 0) {
                            const int64_t targetUs = (int64_t)((double)durUs * (double)m_hudHoverT);
                            const int64_t deltaUs = targetUs - m_lastProgressSeekUs;
                            const bool movedEnough = m_lastProgressSeekUs < 0 ||
                                deltaUs > 200000 || deltaUs < -200000;  // 0.2s
                            const bool cooledDown = !m_lastProgressSeekTimeValid ||
                                std::chrono::duration<float>(now - m_lastProgressSeekTime).count() > 0.12f;
                            if (pressedNow || (movedEnough && cooledDown)) {
                                m_shortPlaybackEndUs = -1;  // user took over scrubbing
                                m_player->seekToUs(targetUs);
                                m_lastProgressSeekUs = targetUs;
                                m_lastProgressSeekTime = now;
                                m_lastProgressSeekTimeValid = true;
                            }
                        }
                    }
                    m_moreMenuOpen = false;
                    ShowPlaybackHud();
                    if (pressedNow) pressedNow = false;
                }
            }

            if (i < 2) m_handOverControl[i] = handHit;
            if (handPressed && handHit) anyHitByPresser = true;
        }

        // Outside click: cancel the delete prompt first, then dismiss the more menu; last click hides HUD.
        // Only the pressing hand's aim decides: a hit that belongs to the other, idle hand must not
        // swallow this press, and an idle hand hovering a button must not click it either.
        if ((pressed[0] || pressed[1]) && !anyHitByPresser) {
            if (m_deleteConfirmOpen) {
                CloseDeleteConfirmDialog();
                ShowPlaybackHud();
            } else if (m_moreMenuOpen) {
                m_moreMenuOpen = false;
                ShowPlaybackHud();
            } else {
                // Defer "tap empty space closes the HUD" until release: holding the same
                // squeeze is the hold-to-mark gesture and needs the HUD on screen.
                if (pressed[0]) m_pendingEmptyClick[0] = true;
                if (pressed[1]) m_pendingEmptyClick[1] = true;
            }
        }
        // Drop photo scrub preview when the trigger leaves the bar.
        if (m_photoMode && !(m_hudHoverProgress && (m_triggerHeld[0] || m_triggerHeld[1]))) {
            m_pendingPhotoSeekIndex = -1;
        }
    }

    void LogColorState() {
        static const char* kNames[] = {"raw", "dlogm-linear", "dlogm-rec709", "dlogm-rec1886", "cinema-rec709", "limited-only"};
        const int mode = std::max(0, std::min(m_colorMode, 5));
        Log::Write(Log::Level::Error,
                   Fmt("color mode=%d %s limited=%d exp=%.3f con=%.3f gamma=%.3f sat=%.3f", mode, kNames[mode],
                       m_limitedExpand ? 1 : 0, m_exposure, m_contrast, m_gamma, m_saturation));
    }

    /**
     * Trigger release over the progress bar. A press on a red clip was held back while
     * waiting for a long press; if it was just a tap, treat it as the usual seek.
     */
    void FinishProgressPress(int hand) {
        if (hand < 0 || hand > 1) return;
        if (m_progressPressMode[hand] == 1 && !m_progressPressLongFired[hand] &&
            m_progressPressShortStart[hand] >= 0 && m_player && !m_photoMode) {
            const int64_t dur = m_player->getDurationUs();
            if (dur > 0) {
                m_shortPlaybackEndUs = -1;  // tapping the bar ends "play just this clip"
                m_player->seekToUs((int64_t)((double)dur * (double)m_progressPressT[hand]));
            }
        }
        m_progressPressMode[hand] = 0;
        m_progressPressShortStart[hand] = -1;
        m_progressPressLongFired[hand] = false;
    }

    void SetInputAction(int hand /*0-left, 1-right*/, controllerInputAction &input) override {
        const float dx = input.x - m_lastInput[hand].x;
        const float dy = input.y - m_lastInput[hand].y;
        
        // Video player OR still-photo browse: trigger shows transport HUD; double-trigger favorites.
        if (m_player || m_photoMode) {
            const auto now = std::chrono::steady_clock::now();
            // Favorite toast keeps HUD visible; ignore it for "was HUD up" click semantics.
            // Modal delete prompt is always on screen, so the squeeze that aims at it
            // must be able to click even when the normal 4 s HUD window has lapsed.
            const bool hudUpBeforeSqueeze =
                m_deleteConfirmOpen || now < m_hudVisibleUntil || m_triggerHeld[0] || m_triggerHeld[1];
            // One squeeze = one gesture. Remember whether the HUD was already on screen when
            // the squeeze began: the analog trigger can cross the 0.55 aim-preview threshold
            // one frame before the 0.7 press edge, and the preview puts the HUD up for 0.4s.
            // Judging click semantics per frame then made the summoning press look like an
            // "empty space click" in UpdateHudInteraction, which hid the HUD on the very
            // frame it appeared — the visible time varied with frame timing / pull speed.
            if (input.triggerValue > 0.55f) {
                if (!m_squeezeActive[hand]) {
                    m_squeezeActive[hand] = true;
                    m_squeezeHudUpAtSqueeze[hand] = hudUpBeforeSqueeze;
                    m_squeezeHadPress[hand] = false;
                    m_pendingEmptyClick[hand] = false;
                    m_hudClosedByClick = false;
                }
                m_triggerHeldThisFrame[hand] = true;
                // Do not re-show a HUD this squeeze already dismissed via an empty-space click.
                if (!m_hudClosedByClick) ShowPlaybackHud(0.4f);
            } else if (input.triggerValue < 0.45f) {
                if (m_squeezeActive[hand]) {
                    m_squeezeActive[hand] = false;
                    FinishProgressPress(hand);
                    const bool emptyClick = m_pendingEmptyClick[hand];
                    m_pendingEmptyClick[hand] = false;
                    const bool wasMarking =
                        m_markHoldArmed[hand] && m_shortMarking && m_shortMarkHand == hand;
                    // Restart the full window on release, so the time the HUD stays up no
                    // longer depends on how long the trigger happened to be held. A click on
                    // empty space hides it now — unless that hold was a mark gesture.
                    if (m_squeezeHadPress[hand] && !m_hudClosedByClick && (!emptyClick || wasMarking)) {
                        ShowPlaybackHud();
                    }
                    // Keep the HUD up while either hand is still recording a clip.
                    if (emptyClick && !m_shortMarking) {
                        HidePlaybackHud();
                        m_hudClosedByClick = true;
                    }
                    m_squeezeHadPress[hand] = false;
                }
            }
            // Only a squeeze that started while the HUD was already up may click (and so close) it.
            const bool hudWasVisible = m_squeezeActive[hand] ? m_squeezeHudUpAtSqueeze[hand] : hudUpBeforeSqueeze;
            if (input.triggerPressed) {
                m_squeezeHadPress[hand] = true;
                const float sinceLast = m_lastTriggerClickValid[hand]
                    ? std::chrono::duration<float>(now - m_lastTriggerClick[hand]).count()
                    : 1.f;
                if (!m_deleteConfirmOpen && m_lastTriggerClickValid[hand] && sinceLast < 0.4f) {
                    // Double-trigger (same hand) → toggle favorite (do not treat as HUD click).
                    bool fav = false;
                    if (ToggleFavoriteViaJni(fav)) {
                        m_favToastOn = fav;
                        m_favToastUntil = now + std::chrono::milliseconds(1500);
                        Log::Write(Log::Level::Info, Fmt("favorite toast %s", fav ? "on" : "off"));
                    }
                    m_triggerPressedPending[hand] = false;
                    m_lastTriggerClickValid[hand] = false;
                    ShowPlaybackHud();
                } else {
                    m_lastTriggerClick[hand] = now;
                    m_lastTriggerClickValid[hand] = true;
                    ShowPlaybackHud();
                    if (hudWasVisible) {
                        m_triggerPressedPending[hand] = true;
                    }
                }
            }

            // Hold-to-mark: a steady squeeze (not aiming at a HUD control, not scrubbing)
            // records a clip from the press position until release. A red pulsing heart
            // appears while recording; short clips are discarded on release.
            if (!m_photoMode && m_player) {
                if (input.triggerValue > 0.70f) {
                    if (!m_markHoldActive[hand]) {
                        m_markHoldActive[hand] = true;
                        m_markHoldArmed[hand] = false;
                        m_markHoldBegan[hand] = now;
                        m_markHoldStartUs[hand] = m_player->getPositionUs();
                    }
                    const bool allowed = !m_deleteConfirmOpen && !m_shortMarking &&
                        m_progressPressMode[hand] == 0 && m_seekingHand != hand && !m_handOverControl[hand] &&
                        !m_player->isPaused();
                    if (!m_markHoldArmed[hand] && allowed &&
                        std::chrono::duration<float>(now - m_markHoldBegan[hand]).count() >=
                            kShortMarkHoldSec) {
                        m_markHoldArmed[hand] = true;
                        m_shortMarking = true;
                        m_shortMarkHand = hand;
                        m_shortMarkStartUs = m_markHoldStartUs[hand];
                        m_shortMarkCurrentUs = m_player->getPositionUs();
                        m_shortMarkStartTime = now;
                        // The empty-space click may have hidden the HUD for this squeeze;
                        // marking brings it back so the red bar and heart are visible.
                        m_hudClosedByClick = false;
                        ShowPlaybackHud();
                        Log::Write(Log::Level::Info,
                                   Fmt("short mark start hand=%d at %lld us", hand,
                                       (long long)m_shortMarkStartUs));
                    }
                    if (m_shortMarking && m_shortMarkHand == hand) {
                        m_shortMarkCurrentUs = m_player->getPositionUs();
                    }
                } else if (input.triggerValue < 0.45f) {
                    if (m_markHoldActive[hand]) {
                        m_markHoldActive[hand] = false;
                        const bool armed = m_markHoldArmed[hand];
                        m_markHoldArmed[hand] = false;
                        if (armed && m_shortMarking && m_shortMarkHand == hand) {
                            const int64_t endUs = m_player->getPositionUs();
                            const int64_t startUs = m_shortMarkStartUs;
                            m_shortMarking = false;
                            m_shortMarkHand = -1;
                            m_shortMarkCurrentUs = -1;
                            AddShortViaJni(startUs, endUs);
                            RefreshHudShorts(true);
                            // The strip stayed up in state while hidden by the mini bar;
                            // re-place it in front of where the user is looking now.
                            RepositionHud();
                            ShowPlaybackHud();
                        }
                        m_shortMarkStartUs = -1;
                    }
                }
            }
        }

        m_lastInput[hand] = input;

        if (input.stickPressed) {
            m_swapEyes = !m_swapEyes;
            m_swapEyesLoaded = true;
            SaveSwapEyesViaJni(m_swapEyes);
            m_equirectBlitTs = -1;
            Log::Write(Log::Level::Info, Fmt("swap eyes %s", m_swapEyes ? "on" : "off"));
        }
        if (input.aPressed) {
            m_colorMode = (m_colorMode + 1) % 6;
            LogColorState();
        }
        if (input.bPressed && hand == 0) { // 左手柄 B 键 (实际上左手柄是 Y 键位置，通常没有 B 键，但保留重置逻辑以防万一)
            m_exposure = 1.0f;
            m_contrast = 1.15f;
            m_gamma = 1.0f;
            m_saturation = 1.08f;
            Log::Write(Log::Level::Error, "color knobs reset");
            LogColorState();
        }
        if (input.xPressed) {
            m_limitedExpand = !m_limitedExpand;
            LogColorState();
        }

        // ==========================
        // 摇杆控制逻辑 (连续快进/快退 & 图像调整)
        // ==========================
        auto now = std::chrono::steady_clock::now();
        // Seek only at the end of the stick. Half deflection must not move playback.
        const float kSeekEngage = 0.85f;
        const float kSeekRelease = 0.70f;
        const float kDeadzoneY = 0.25f;

        // 如果我们在进行快进/快退 (优先权高于其他图像调节)
        if (m_photoMode) {
            if (!m_deleteConfirmOpen && fabsf(input.x) > 0.65f) {
                if (!m_photoStickLatched) {
                    m_photoStickLatched = true;
                    m_photoStickHand = hand;
                    ShiftPhotoViaJni(input.x > 0.f ? 1 : -1);
                }
            } else if (m_photoStickLatched && m_photoStickHand == hand && fabsf(input.x) < 0.3f) {
                m_photoStickLatched = false;
                m_photoStickHand = -1;
            }
        } else if (m_player && !m_deleteConfirmOpen && fabsf(input.x) > kSeekEngage &&
                   (m_seekingHand == -1 || m_seekingHand == hand)) {
            // 拨一下跳 10 秒；按住超过阈值后才连续快进，速度比以前慢。
            if (m_seekingHand == -1) {
                m_seekingHand = hand;
                m_seekContinuous = false;
                m_shortPlaybackEndUs = -1;  // user took over with the stick
                m_seekDeflectStart = now;
                m_pendingSeekTargetUs = m_player->getPositionUs();
                m_pendingSeekTargetUs += (input.x > 0.f ? 1 : -1) * kSeekStepUs;
                if (m_pendingSeekTargetUs < 0) m_pendingSeekTargetUs = 0;
                if (m_player->getDurationUs() > 0 && m_pendingSeekTargetUs > m_player->getDurationUs()) {
                    m_pendingSeekTargetUs = m_player->getDurationUs();
                }
                m_scrubHintPosUs = m_pendingSeekTargetUs;
                m_player->seekToUs(m_pendingSeekTargetUs);
                m_lastLiveSeekTime = now;
                m_lastSeekTickTime = now;
            } else if (!m_seekContinuous) {
                const float held = std::chrono::duration<float>(now - m_seekDeflectStart).count();
                if (held >= kSeekHoldBeforeRepeatSec) {
                    m_seekContinuous = true;
                    m_lastSeekTickTime = now;
                }
            } else {
                float dt = std::chrono::duration<float>(now - m_lastSeekTickTime).count();
                // 限制 dt，防止偶发的卡顿导致单次累加过大
                if (dt > 0.5f) dt = 0.5f;

                // 动态速度: 当摇杆拨到底(1.0)时，速度更快
                float speedFactor = (fabsf(input.x) - kSeekEngage) / (1.0f - kSeekEngage);
                if (speedFactor < 0.f) speedFactor = 0.f;
                if (speedFactor > 1.f) speedFactor = 1.f;

                float speedUs = kSeekContinuousMinUs + speedFactor * (kSeekContinuousMaxUs - kSeekContinuousMinUs);
                float delta = (input.x > 0 ? 1.f : -1.f) * speedUs * dt;

                m_pendingSeekTargetUs += (int64_t)delta;
                if (m_pendingSeekTargetUs < 0) m_pendingSeekTargetUs = 0;
                if (m_player->getDurationUs() > 0 && m_pendingSeekTargetUs > m_player->getDurationUs()) {
                    m_pendingSeekTargetUs = m_player->getDurationUs();
                }
                m_scrubHintPosUs = m_pendingSeekTargetUs;

                m_lastSeekTickTime = now;
                // Live preview while scrubbing (especially when paused).
                float sinceLive = std::chrono::duration<float>(now - m_lastLiveSeekTime).count();
                if (sinceLive > 0.15f) {
                    m_player->seekToUs(m_pendingSeekTargetUs);
                    m_lastLiveSeekTime = now;
                }
            }
        } else if (!m_photoMode && m_seekingHand == hand && fabsf(input.x) < kSeekRelease) {
            // 停止连续快进/快退，执行实际的跳转。只留小进度条，不弹出主 HUD。
            if (m_pendingSeekTargetUs >= 0) {
                m_scrubHintPosUs = m_pendingSeekTargetUs;
                m_player->seekToUs(m_pendingSeekTargetUs);
                m_pendingSeekTargetUs = -1;
            }
            m_seekingHand = -1;
            m_seekContinuous = false;
            m_scrubHintUntil = now + std::chrono::milliseconds((int)(kScrubHintSeconds * 1000.f));
        }

        // 图像调整逻辑：只有当前未在进行快进/快退时才允许调整图像，且彻底屏蔽了 X 轴引起的图像调整
        if (m_seekingHand == -1) {
            float sy = (fabsf(input.y) < kDeadzoneY) ? 0.f : input.y;
            
            if (input.hand == 1) {
                // 右摇杆上下：调节曝光
                m_exposure = std::max(0.2f, std::min(3.0f, m_exposure + sy * 0.006f));
            } else if (m_options->VideoMode == "190-FISHEYE" || m_options->VideoMode == "200-FISHEYE-TB"
                       || m_options->VideoMode == "360" || m_options->VideoMode == "SBS-ERP-VR180") {
                // 左摇杆上下 (特殊模式)：调节伽马
                m_gamma = std::max(0.4f, std::min(2.2f, m_gamma + sy * -0.004f));
            } else {
                // 左摇杆上下 (普通模式)：调节距离
                m_disdance += sy * (-0.01f);
                if (m_disdance > -0.1f) {
                    m_disdance = -0.1f;
                }
            }
        }
    };

   private:
    /**
     * Stabilizer switch: `setprop debug.player.stab 0` turns the .osv gyro warp off for
     * one launch, which is how a stabilizer-matrix fault is told apart from a decode or
     * projection fault when the picture looks warped or torn.
     */
    bool StabEnabled() {
        if (m_stabOverride < 0) {
            char value[PROP_VALUE_MAX] = {};
            m_stabOverride = 1;
            if (__system_property_get("debug.player.stab", value) > 0) {
                m_stabOverride = (std::atoi(value) != 0) ? 1 : 0;
            }
        }
        return m_stabOverride != 0;
    }

    /**
     * Diagnostic: one-shot dump of the rendered eye buffer (video only, before the HUD)
     * as a raw P6 PPM, enabled with `setprop debug.player.dump_eye <path prefix>`.
     *
     * The Pico runtime offers no VR screenshot through adb (the 2D mirror stays blank and
     * both `screencap` and `screenrecord` return white), so this is the only way to see
     * the pixels the app actually renders — used to compare eye-buffer sizes and to tell
     * aliasing in our reprojection apart from aliasing already in the source.
     */
    void MaybeDumpEyeBuffer(int w, int h, int eye) {
        if (!m_dumpEyeInit) {
            m_dumpEyeInit = true;
            char value[PROP_VALUE_MAX] = {};
            if (__system_property_get("debug.player.dump_eye", value) > 0) {
                m_dumpEyePath = value;
            }
        }
        if (m_dumpEyePath.empty() || eye < 0 || eye > 1 || m_dumpEyeDone[eye] || w <= 0 || h <= 0) return;
        m_dumpEyeDone[eye] = true;

        std::vector<uint8_t> pixels((size_t)w * (size_t)h * 4);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        const GLenum err = glGetError();
        if (err != GL_NO_ERROR) {
            Log::Write(Log::Level::Warning, Fmt("eye dump readback gl error 0x%x", (unsigned)err));
            return;
        }

        char path[1024];
        snprintf(path, sizeof(path), "%s_e%d_%dx%d.ppm", m_dumpEyePath.c_str(), eye, w, h);
        FILE* f = fopen(path, "wb");
        if (!f) {
            Log::Write(Log::Level::Warning, Fmt("eye dump open failed: %s", path));
            return;
        }
        fprintf(f, "P6\n%d %d\n255\n", w, h);
        for (int y = h - 1; y >= 0; --y) {
            const uint8_t* row = pixels.data() + (size_t)y * (size_t)w * 4;
            for (int x = 0; x < w; ++x) {
                fwrite(row + (size_t)x * 4, 1, 3, f);
            }
        }
        fclose(f);
        Log::Write(Log::Level::Info, Fmt("eye dump %s (%dx%d)", path, w, h));
    }

#ifdef XR_USE_PLATFORM_ANDROID
    XrGraphicsBindingOpenGLESAndroidKHR m_graphicsBinding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
#endif

    std::list<std::vector<XrSwapchainImageOpenGLESKHR>> m_swapchainImageBuffers;
    /** debug.player.dump_eye: one-shot eye-buffer PPM dump (diagnostics only). */
    bool m_dumpEyeInit{false};
    bool m_dumpEyeDone[2]{false, false};
    int m_dumpSettleFrames{0};
    std::string m_dumpEyePath;
    /** debug.player.stab: -1 = read on first use, 0 = forced off, 1 = default. */
    int m_stabOverride{-1};
    CPlayer* m_player{nullptr};
    // Per hand: a press / hold belongs to the hand that produced it. Both rays may hover,
    // but only the squeezing hand's ray is allowed to click or drag HUD controls.
    bool m_triggerPressedPending[2]{false, false};
    bool m_triggerHeld[2]{false, false};
    bool m_triggerHeldThisFrame[2]{false, false};
    // Per-hand squeeze gesture state: true while trigger > 0.55 (aim preview), plus whether
    // the HUD was already on screen when that squeeze began (decides click semantics).
    bool m_squeezeActive[2]{false, false};
    bool m_squeezeHudUpAtSqueeze[2]{false, false};
    bool m_squeezeHadPress[2]{false, false};
    // Empty-space click closed the HUD during the current squeeze; do not revive it on release.
    bool m_hudClosedByClick{false};
    bool m_lastTriggerClickValid[2]{false, false};
    std::chrono::steady_clock::time_point m_lastTriggerClick[2]{};
    bool m_favToastOn{false};
    std::chrono::steady_clock::time_point m_favToastUntil{};
    bool m_hudHoverProgress{false};
    bool m_hudHoverPlayPause{false};
    bool m_hudHoverPrev{false};
    bool m_hudHoverNext{false};
    bool m_hudHoverSlow{false};
    bool m_hudHoverVolume{false};
    bool m_hudHoverMore{false};
    bool m_hudHoverPlayMode{false};
    bool m_hudHoverDelete{false};
    bool m_moreMenuOpen{false};
    // HUD delete confirmation (modal panel with browser-dialog wording).
    bool m_deleteConfirmOpen{false};
    bool m_hudHoverDeleteYes{false};
    bool m_hudHoverDeleteNo{false};
    std::string m_deleteConfirmText;
    std::string m_deleteConfirmTitle;
    std::string m_deleteConfirmActionLabel;
    std::string m_deleteCancelLabel;
    // Shorts: a red progress range can be long-pressed to delete one clip.
    bool m_shortDeleteConfirm{false};
    int64_t m_shortDeleteStartUs{-1};
    std::vector<std::pair<int64_t, int64_t>> m_hudShorts;
    std::chrono::steady_clock::time_point m_hudShortsRefreshAt{};
    bool m_shortMarking{false};
    int m_shortMarkHand{-1};
    int64_t m_shortMarkStartUs{-1};
    int64_t m_shortMarkCurrentUs{-1};
    /** Shorts page: clip range; at the end see {@link #m_playAutoNext}. */
    int64_t m_shortPlaybackEndUs{-1};
    int64_t m_shortPlaybackStartUs{-1};
    /**
     * HUD 循环 / 连播 toggle (VideoPrefs "play_auto_next", read in SetPlayer):
     * false = loop the current video / clip, true = auto-play the next one.
     */
    bool m_playAutoNext{false};
    /** One auto-next request per playback, so a failed hand-off cannot retrigger. */
    bool m_autoNextRequested{false};
    /** A rewind was issued; wait until the playhead is back inside the range. */
    bool m_shortRewindPending{false};
    std::chrono::steady_clock::time_point m_shortMarkStartTime{};
    bool m_markHoldActive[2]{false, false};
    bool m_markHoldArmed[2]{false, false};
    std::chrono::steady_clock::time_point m_markHoldBegan[2]{};
    int64_t m_markHoldStartUs[2]{-1, -1};
    // Per hand: the ray is poised over a clickable HUD control (suppresses hold-to-mark).
    bool m_handOverControl[2]{false, false};
    // Empty-space click is applied on release: if the same squeeze turns into a
    // hold-to-mark gesture, the HUD must stay up instead of vanishing at the press.
    bool m_pendingEmptyClick[2]{false, false};
    // Trigger press on the progress bar: 0 none, 1 waiting for long-press delete, 2 scrub.
    int m_progressPressMode[2]{0, 0};
    float m_progressPressT[2]{0.f, 0.f};
    std::chrono::steady_clock::time_point m_progressPressAt[2]{};
    int64_t m_progressPressShortStart[2]{-1, -1};
    bool m_progressPressLongFired[2]{false, false};
    GLuint m_deleteConfirmMsgTex{0};
    int m_deleteConfirmMsgW{0};
    int m_deleteConfirmMsgH{0};
    std::string m_deleteConfirmMsgKey;
    bool m_hasPrevVideo{false};
    bool m_hasNextVideo{false};
    bool m_adjacentAvailCached{false};
    bool m_wantsExitPlayback{false};
    float m_hudHoverT{0.f};
    float m_hudHoverVolumeT{0.f};
    bool m_volumeSliderOpen{false};
    bool m_volumeSliderHot{false};
    // Headset media volume shown by the HUD, plus the last value written through JNI.
    float m_hudVolume{1.f};
    bool m_hudVolumeValid{false};
    std::chrono::steady_clock::time_point m_hudVolumePollAt{};
    float m_volumeSetValue{-1.f};
    bool m_volumeSetValid{false};
    jmethodID m_getVolumeMid{nullptr};
    jmethodID m_setVolumeMid{nullptr};
    std::chrono::steady_clock::time_point m_hudVisibleUntil{};
    controllerInputAction m_lastInput[2];

    int64_t m_pendingSeekTargetUs{-1};
    int64_t m_scrubHintPosUs{-1};
    std::chrono::steady_clock::time_point m_scrubHintUntil{};
    std::chrono::steady_clock::time_point m_lastSeekTickTime{};
    std::chrono::steady_clock::time_point m_lastLiveSeekTime{};
    int64_t m_lastProgressSeekUs{-1};
    std::chrono::steady_clock::time_point m_lastProgressSeekTime{};
    bool m_lastProgressSeekTimeValid{false};
    int m_seekingHand{-1};
    bool m_seekContinuous{false};
    std::chrono::steady_clock::time_point m_seekDeflectStart{};

    GLuint m_swapchainFramebuffer{0};
    GLuint m_program{0};
    GLuint m_uiProgram{0};
    GLint m_uiColorLoc{-1};
    GLint m_uiRectLoc{-1};
    GLint m_uiRadiusLoc{-1};
    GLint m_uiAspectLoc{-1};
    GLint m_uiModeLoc{-1};
    GLint m_uiTimeSecLoc{-1};
    GLint m_uiTimeFmtLoc{-1};
    GLint m_uiTexLoc{-1};
    GLint m_uiMVPLoc{-1};
    GLuint m_deleteLabelTex{0};
    int m_deleteLabelW{0};
    int m_deleteLabelH{0};
    bool m_deleteLabelTried{false};
    std::string m_deleteLabelCached;
    jmethodID m_makeHudLabelMid{nullptr};
    // Font-rasterized HUD strings (time / buffer speed / slow-mo label).
    std::vector<HudTextTexture> m_hudTextCache;
    uint64_t m_hudTextTick{0};
    jmethodID m_makeHudTextMid{nullptr};
    // HUD title: current file name above the progress bar. Cached for the session;
    // photo browsing refreshes it whenever the queue index moves.
    std::string m_hudTitle;
    int m_hudTitlePhotoIndex{-1};
    std::chrono::steady_clock::time_point m_hudTitleRetryAt{};
    jmethodID m_makeHudTitleMid{nullptr};
    jmethodID m_getHudMediaTitleMid{nullptr};
    jmethodID m_getHudDeleteLabelMid{nullptr};
    jmethodID m_getHudDeleteConfirmTextMid{nullptr};
    jmethodID m_getHudCancelLabelMid{nullptr};
    jmethodID m_makeHudDialogTextMid{nullptr};
    jmethodID m_deleteCurrentMid{nullptr};
    jmethodID m_bufIsBufferingMid{nullptr};
    jmethodID m_bufSpeedMid{nullptr};
    jmethodID m_toggleFavoriteMid{nullptr};
    jmethodID m_getShortsForHudMid{nullptr};
    jmethodID m_addShortMid{nullptr};
    jmethodID m_deleteShortAtMid{nullptr};
    jmethodID m_getHudShortDeleteTitleMid{nullptr};
    jmethodID m_getHudShortDeleteConfirmTextMid{nullptr};
    jmethodID m_getPlaybackEndUsMid{nullptr};
    jmethodID m_getPlaybackStartUsMid{nullptr};
    jmethodID m_advanceShortLoopMid{nullptr};
    jmethodID m_getPlayAutoNextMid{nullptr};
    jmethodID m_setPlayAutoNextMid{nullptr};
    jmethodID m_hasPrevMid{nullptr};
    jmethodID m_hasNextMid{nullptr};
    jmethodID m_requestPlayAdjacentMid{nullptr};
    jmethodID m_getPlayQueueIndexMid{nullptr};
    jmethodID m_getPlayQueueSizeMid{nullptr};
    int m_photoIndex{-1};
    int m_photoCount{0};
    int m_pendingPhotoSeekIndex{-1};
    int m_lastPhotoSeekIndex{-1};

    XrMatrix4x4f m_hudModelMatrix;
    bool m_hudMatrixValid{false};
    XrPosef m_lastViewPose{};
    XrPosef m_hudPose{};
    XrPosef m_lastAimPoses[2]{};
    bool m_lastAimValid[2]{false};
    GLint m_modelViewProjectionUniformLocation{0};
    GLint m_videoTexLocation{0};
    GLint m_texMatrixLocation{0};
    GLint m_fisheyeLocation{0};
    GLint m_fisheyeHalfFovLocation{0};
    GLint m_uvScaleLocation{-1};
    GLint m_uvOffsetLocation{-1};
    GLint m_stabMatLoc{-1};
    GLint m_stabPrevMatLoc{-1};
    GLint m_stabOnLoc{-1};
    GLint m_stillTexLoc{-1};
    GLint m_useStillLoc{-1};
    GLint m_interpPrevLoc{-1};
    GLint m_interpCurrLoc{-1};
    GLint m_useInterpLoc{-1};
    GLint m_interpTLoc{-1};
    GLuint m_stillTex{0};
    bool m_stillReady{false};
    bool m_photoMode{false};
    bool m_photoStickLatched{false};
    int m_photoStickHand{-1};
    bool m_swapEyes{false};
    bool m_swapEyesLoaded{false};
    jmethodID m_shiftPhotoMid{nullptr};
    jmethodID m_setSwapEyesMid{nullptr};
    GLint m_colorModeLocation{0};
    GLint m_limitedLocation{0};
    GLint m_exposureLocation{0};
    GLint m_contrastLocation{0};
    GLint m_gammaLocation{0};
    GLint m_satLocation{0};
    GLuint m_vao{0};
    GLuint m_meshVbo{0};
    GLuint m_meshEbo{0};
    GLuint m_apos{0};
    GLuint m_atex{0};

    GLuint m_equirectProgram{0};
    GLuint m_equirectVao{0};
    GLint m_eqVideoTexLoc{-1};
    GLint m_eqTexMatrixLoc{-1};
    GLint m_eqColorModeLoc{-1};
    GLint m_eqLimitedLoc{-1};
    GLint m_eqExposureLoc{-1};
    GLint m_eqContrastLoc{-1};
    GLint m_eqGammaLoc{-1};
    GLint m_eqSatLoc{-1};
    GLint m_eqCentralHLoc{-1};
    GLint m_eqUpperVLoc{-1};
    GLint m_eqLowerVLoc{-1};
    GLint m_eqUnwrapLoc{-1};
    GLint m_eqUvScaleLoc{-1};
    GLint m_eqUvOffsetLoc{-1};
    bool m_videoFromCompositor{false};

    // Slow-mo crossfade history between decoded frames.
    bool m_interpWasOn{false};
    int m_slowMoFiMode{1};  // 0=off, 1=crossfade (default)
    jmethodID m_getSlowMoFiMid{nullptr};
    int64_t m_slowMoFiRefreshNs{0};
    bool m_slowMoFiSlow{false};
    GLuint m_warpProgram{0};
    GLuint m_oesCopyProgram{0};
    GLint m_warpPrevLoc{-1};
    GLint m_warpCurrLoc{-1};
    GLint m_warpTLoc{-1};
    GLint m_oesCopyVideoLoc{-1};
    GLint m_oesCopyMatrixLoc{-1};
    GLuint m_histTex[2][2]{};
    int m_histW{0};
    int m_histH{0};
    int m_histSlots{0};
    int m_histSlot[2]{0, 0};
    int m_histCount[2]{0, 0};
    int64_t m_histTs[2][2]{};
    int64_t m_histMediaUs[2][2]{{-1, -1}, {-1, -1}};
    int64_t m_histArriveNs[2][2]{};
    int m_histGrade{-1};
    float m_lastSubmittedT{-1.f};

    // Real defaults come from ConfigureColorPipeline(), which inspects the color
    // swapchain format the runtime picked (sRGB vs linear RGBA8).
    int m_colorMode{2};
    float m_contrast{1.05f};
    float m_saturation{1.02f};
    bool m_displayReferredBuffer{true};
    bool m_limitedExpand{false};
    bool m_showModePatch{false};  // debug corner swatch; keep off (Equirect2 maps it into a left-eye wedge)
    float m_exposure{1.0f};
    float m_gamma{1.0f};

    // Map color buffer to associated depth buffer. This map is populated on demand.
    std::map<uint32_t, uint32_t> m_colorToDepthMap;
    std::shared_ptr<Options> m_options;
    float m_radius = 50;
    uint32_t m_vertexCount{};
    std::vector<float> m_vertexCoordData;
    std::vector<GLuint> m_indices;

    int32_t m_videoWidth{0};
    int32_t m_videoHeight{0};
    GLuint m_oesTex[2]{0, 0};
    jobject m_stObj[2]{nullptr, nullptr};
    jobject m_sfObj[2]{nullptr, nullptr};
    ANativeWindow* m_videoWin[2]{nullptr, nullptr};
    jmethodID m_stUpdate{nullptr};
    jmethodID m_stGetMatrix{nullptr};
    jmethodID m_stGetTs{nullptr};
    int64_t m_videoTsNs[2]{0, 0};
    int64_t m_equirectBlitTs{-1};
    int m_gradeSerial{0};
    int m_equirectBlitGrade{-1};
    jfloatArray m_texMatrixArr{nullptr};
    float m_texMatrix[2][16]{};
    bool m_videoReady{false};
    /** Single-plane modes: SurfaceTexture latched once before L/R draws. */
    bool m_singlePlaneTexLatched{false};
    int64_t m_vtLogNs{0};
    int m_vtFrames{0};
    VideoSurfaceSync m_sync;

    XrPosef m_pose = Translation({0.f, 0.f, -3.0f});
    XrVector3f m_scale{1.8, 1.0, 1.0};
    float m_disdance = -3.0f;
};
}  // namespace

std::shared_ptr<IGraphicsPlugin> CreateGraphicsPlugin_OpenGLES(const std::shared_ptr<Options>& options, std::shared_ptr<IPlatformPlugin> platformPlugin) {
    return std::make_shared<OpenGLESGraphicsPlugin>(options, platformPlugin);
}

#endif
