package com.vrcam.osvplayer;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.database.Cursor;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LauncherActivity extends Activity {
    private static final int REQ_PERM = 1001;
    private static final int REQ_MANAGE_STORAGE = 1002;
    private static final int MODE_LOCAL = 0;
    private static final int MODE_SMB = 1;
    private static final int MODE_FAV = 2;
    private static final int MODE_ABOUT = 3;
    private static final int MODE_SETTINGS = 4;
    private static final int MODE_SHORTS = 5;
    private static final int ICON_LOCAL = 0;
    private static final int ICON_SMB = 1;
    private static final int ICON_FAV = 2;
    private static final int ICON_USB = 3;
    private static final int ICON_ABOUT = 4;
    private static final int ICON_SETTINGS = 5;
    private static final int ICON_SHORTS = 6;
    /** Packaged guides: Chinese {@code user_guide.md}, English {@code user_guide_en.md}. */
    private static final String USER_GUIDE_ASSET_ZH = "user_guide.md";
    private static final String USER_GUIDE_ASSET_EN = "user_guide_en.md";
    /** Favorites: root shows Videos/Photos folders; then each folder's list. */
    private static final int FAV_ROOT = 0;
    private static final int FAV_VIDEOS = 1;
    private static final int FAV_PHOTOS = 2;
    private static final String FAV_PATH_VIDEOS = "__fav__/videos";
    private static final String FAV_PATH_PHOTOS = "__fav__/photos";
    /** Per-directory sort. Default is creation time, newest first. */
    private static final String SORT_DEFAULT = "ctime:desc";
    /** Last {@code versionCode} for which About was auto-opened (first install / upgrade). */
    private static final String PREF_LAST_SEEN_VERSION = "last_seen_version_code";

    /**
     * Set when this activity finishes only to hand the 2D window over to VrActivity
     * (OS 6+). In that case the SMB session/fd already opened for playback belongs
     * to VrActivity, which peekCurrent()'d it and will releaseOwned() on its own.
     * onDestroy() must NOT releaseCurrent() here, or it closes the proxy fd before
     * the native player can call setDataSourceFd() -> black screen.
     */
    private boolean mHandoffSmbToVr;

    /** Removable / secondary volume shown as a left-nav entry. */
    private static final class ExtVolume {
        final String id;
        final String label;
        final File root;

        ExtVolume(String id, String label, File root) {
            this.id = id;
            this.label = label;
            this.root = root;
        }
    }

    private LinearLayout mFileList;
    private TextView mStatus;
    private TextView mPathView;
    private Button mTabLocal;
    private Button mTabSmb;
    private Button mTabFav;
    private Button mTabShorts;
    private Button mTabSettings;
    private Button mTabAbout;
    private LinearLayout mUsbTabsHost;
    private AppLang L = AppLang.of(null);
    private final List<Button> mUsbButtons = new ArrayList<>();
    private Button mUpBtn;
    private Button mRefreshBtn;
    private Button mAddHostBtn;
    private Button mSortBtn;
    private Button mSelectBtn;
    private Button mDeleteBtn;
    private Button mCancelSelectBtn;
    private boolean mStorageReceiverRegistered;
    /** Settings → rebuild index: one scan at a time. */
    private boolean mIndexRebuilding;
    private Button mRebuildBtn;

    private final BroadcastReceiver mStorageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUsbSideNav();
        }
    };

    private int mMode = MODE_LOCAL;
    /** Root of the current local volume (primary or USB). */
    private File mLocalRoot;
    private File mLocalDir;
    /** null = host scan list; set after opening a host */
    private String mSmbHost;
    /** share or share/sub when inside a share; empty = share list for current host */
    private String mSmbPath = "";
    /** Favorites section when {@link #mMode} == {@link #MODE_FAV}. */
    private int mFavSection = FAV_ROOT;
    private Uri mPendingUri;
    private ThumbnailCache mThumbs;
    private SmbPlayCache mSmbCache;
    private final ExecutorService mIo = Executors.newSingleThreadExecutor();
    /** Long index scans must not block browsing / cover loads on {@link #mIo}. */
    private final ExecutorService mRebuildIo = Executors.newSingleThreadExecutor();
    private volatile boolean mScanning;
    /** .osv / .mp4 entries from the last directory listing (browse order). */
    private final List<BrowserEntry> mLastOsvPlaylist = new ArrayList<>();
    /** .jpg / .png entries from the last directory listing. */
    private final List<BrowserEntry> mLastPhotoPlaylist = new ArrayList<>();
    /** Shorts page: every clip in grid order (HUD prev/next walks this list). */
    private final List<VrActivity.ShortClip> mShortsClips = new ArrayList<>();
    /** Current folder listing (for multi-select delete). */
    private final List<BrowserEntry> mVisibleEntries = new ArrayList<>();
    private boolean mSelecting;
    /** A HUD-queued delete is running; do not consume play/adjacent flags yet. */
    private boolean mDeferredDelete;
    private final Set<String> mSelectedPaths = new LinkedHashSet<>();
    private Collator mNameCollator = Collator.getInstance(Locale.US);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        refreshLang();
        mThumbs = new ThumbnailCache(this);
        mSmbCache = new SmbPlayCache(this);
        mLocalRoot = primaryStorage();
        mLocalDir = mLocalRoot;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(0xFF101018);
        int pad = dp(6);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setGravity(Gravity.CENTER_HORIZONTAL);
        mTabLocal = makeSideNav(L.navLocal(), ICON_LOCAL, true);
        mTabSmb = makeSideNav(L.navSmb(), ICON_SMB, false);
        mTabFav = makeSideNav(L.navFav(), ICON_FAV, false);
        mTabShorts = makeSideNav(L.navShorts(), ICON_SHORTS, false);
        mTabSettings = makeSideNav(L.navSettings(), ICON_SETTINGS, false);
        mTabAbout = makeSideNav(L.navAbout(), ICON_ABOUT, false);
        mUsbTabsHost = new LinearLayout(this);
        mUsbTabsHost.setOrientation(LinearLayout.VERTICAL);
        mUsbTabsHost.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navLp.bottomMargin = dp(8);
        mTabLocal.setLayoutParams(navLp);
        mTabSmb.setLayoutParams(navLp);
        mTabFav.setLayoutParams(navLp);
        mTabShorts.setLayoutParams(navLp);
        mTabSettings.setLayoutParams(navLp);
        mTabAbout.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mTabLocal.setOnClickListener(v -> {
            File primary = primaryStorage();
            if (!samePath(mLocalRoot, primary)) {
                mLocalRoot = primary;
                mLocalDir = primary;
            }
            setMode(MODE_LOCAL);
        });
        mTabSmb.setOnClickListener(v -> setMode(MODE_SMB));
        mTabFav.setOnClickListener(v -> setMode(MODE_FAV));
        mTabShorts.setOnClickListener(v -> setMode(MODE_SHORTS));
        mTabSettings.setOnClickListener(v -> setMode(MODE_SETTINGS));
        mTabAbout.setOnClickListener(v -> setMode(MODE_ABOUT));
        side.addView(mTabLocal);
        side.addView(mTabSmb);
        side.addView(mUsbTabsHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        side.addView(mTabFav);
        side.addView(mTabShorts);
        side.addView(mTabSettings);
        side.addView(mTabAbout);
        ScrollView sideScroll = new ScrollView(this);
        sideScroll.setFillViewport(true);
        sideScroll.setVerticalScrollBarEnabled(false);
        sideScroll.addView(side, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sideScroll, new LinearLayout.LayoutParams(sideNavWidth(), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.setPadding(dp(8), 0, 0, 0);

        mStatus = new TextView(this);
        mStatus.setTextColor(0xFF8AB4F8);
        mStatus.setTextSize(12);
        mStatus.setPadding(0, 0, 0, dp(4));
        mStatus.setText(L.preparing());
        main.addView(mStatus);

        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);

        mUpBtn = makeButton(L.up(), 0xFF3C4043);
        compactToolbarButton(mUpBtn);
        mUpBtn.setLayoutParams(toolbarButtonLp(false));
        mUpBtn.setOnClickListener(v -> goUp());
        pathRow.addView(mUpBtn);

        mPathView = new TextView(this);
        mPathView.setTextColor(0xFFE8EAED);
        mPathView.setTextSize(12);
        mPathView.setPadding(dp(8), 0, 0, 0);
        mPathView.setMaxLines(1);
        mPathView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        pathRow.addView(mPathView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mSortBtn = makeButton(L.sort(), 0xFF3C4043);
        compactToolbarButton(mSortBtn);
        mSortBtn.setLayoutParams(toolbarButtonLp(true));
        mSortBtn.setOnClickListener(v -> showSortMenu(v));
        pathRow.addView(mSortBtn);

        mRefreshBtn = makeButton(L.refresh(), 0xFF1A73E8);
        compactToolbarButton(mRefreshBtn);
        mRefreshBtn.setLayoutParams(toolbarButtonLp(true));
        mRefreshBtn.setOnClickListener(v -> reload());
        pathRow.addView(mRefreshBtn);

        mSelectBtn = makeButton(L.select(), 0xFF3C4043);
        compactToolbarButton(mSelectBtn);
        mSelectBtn.setLayoutParams(toolbarButtonLp(true));
        mSelectBtn.setVisibility(View.GONE);
        mSelectBtn.setOnClickListener(v -> enterSelectMode());
        pathRow.addView(mSelectBtn);

        mDeleteBtn = makeButton(L.delete(), 0xFFD93025);
        compactToolbarButton(mDeleteBtn);
        mDeleteBtn.setLayoutParams(toolbarButtonLp(true));
        mDeleteBtn.setVisibility(View.GONE);
        mDeleteBtn.setOnClickListener(v -> confirmDeleteSelected());
        pathRow.addView(mDeleteBtn);

        mCancelSelectBtn = makeButton(L.cancel(), 0xFF3C4043);
        compactToolbarButton(mCancelSelectBtn);
        mCancelSelectBtn.setLayoutParams(toolbarButtonLp(true));
        mCancelSelectBtn.setVisibility(View.GONE);
        mCancelSelectBtn.setOnClickListener(v -> exitSelectMode(true));
        pathRow.addView(mCancelSelectBtn);

        mAddHostBtn = makeButton(L.add(), 0xFF3C4043);
        compactToolbarButton(mAddHostBtn);
        mAddHostBtn.setLayoutParams(toolbarButtonLp(true));
        mAddHostBtn.setVisibility(View.GONE);
        mAddHostBtn.setOnClickListener(v -> promptAddHost());
        pathRow.addView(mAddHostBtn);
        main.addView(pathRow);

        ScrollView scroll = new ScrollView(this);
        scroll.setPadding(0, dp(6), 0, 0);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(true);
        mFileList = new LinearLayout(this);
        mFileList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(mFileList);
        main.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(main, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        setContentView(root);
        registerStorageReceiver();
        refreshUsbSideNav();

        Uri uri = getIntent() != null ? getIntent().getData() : null;
        if (uri != null && Intent.ACTION_VIEW.equals(getIntent().getAction())) {
            mPendingUri = uri;
            mStatus.setText(L.openingSelected());
        }

        // Android 11+: prefer all-files access (covers .osv / mp4 / jpg browse+delete).
        // Older APIs: legacy READ_EXTERNAL_STORAGE (manifest maxSdkVersion=32).
        if (needManageStoragePermission()) {
            promptManageStorage();
        } else if (needStoragePermission()) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERM);
        } else {
            onReady();
        }
    }

    private EditText makeEdit(String value, String hint) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xFF9AA0A6);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setBackgroundColor(0xFF1E1E28);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        e.setLayoutParams(lp);
        return e;
    }

    private Button makeSideNav(String text, int iconKind, boolean active) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(4), dp(10), dp(4), dp(8));
        int icon = dp(22);
        Drawable d = navIcon(iconKind);
        d.setBounds(0, 0, icon, icon);
        b.setCompoundDrawables(null, d, null, null);
        b.setCompoundDrawablePadding(dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0xFF1A73E8 : 0xFF2A2A36);
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        return b;
    }

    /** White stroke icon: local video, SMB share nodes, or favorites heart. */
    private Drawable navIcon(int kind) {
        final float sw = dp(2);
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path path = new Path();

            @Override
            public void draw(Canvas canvas) {
                float w = getBounds().width();
                float h = getBounds().height();
                if (w <= 0 || h <= 0) return;
                paint.setColor(Color.WHITE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(sw);
                if (kind == ICON_LOCAL) {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(w * 0.10f, h * 0.16f, w * 0.90f, h * 0.84f,
                            w * 0.10f, w * 0.10f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    Path tri = new Path();
                    tri.moveTo(w * 0.40f, h * 0.34f);
                    tri.lineTo(w * 0.40f, h * 0.66f);
                    tri.lineTo(w * 0.68f, h * 0.50f);
                    tri.close();
                    canvas.drawPath(tri, paint);
                } else if (kind == ICON_FAV) {
                    path.reset();
                    float cx = w * 0.5f;
                    path.moveTo(cx, h * 0.88f);
                    path.cubicTo(w * 0.08f, h * 0.55f, w * -0.02f, h * 0.12f, cx, h * 0.32f);
                    path.cubicTo(w * 1.02f, h * 0.12f, w * 0.92f, h * 0.55f, cx, h * 0.88f);
                    path.close();
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawPath(path, paint);
                } else if (kind == ICON_SHORTS) {
                    // Scissors: two blade lines + finger rings.
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(w * 0.30f, h * 0.28f, w * 0.78f, h * 0.74f, paint);
                    canvas.drawLine(w * 0.30f, h * 0.74f, w * 0.78f, h * 0.28f, paint);
                    canvas.drawCircle(w * 0.24f, h * 0.20f, w * 0.10f, paint);
                    canvas.drawCircle(w * 0.24f, h * 0.82f, w * 0.10f, paint);
                } else if (kind == ICON_USB) {
                    // USB stick: body + connector.
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(w * 0.28f, h * 0.30f, w * 0.72f, h * 0.88f,
                            w * 0.08f, w * 0.08f, paint);
                    canvas.drawRect(w * 0.38f, h * 0.10f, w * 0.62f, h * 0.32f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(w * 0.50f, h * 0.58f, w * 0.07f, paint);
                } else if (kind == ICON_ABOUT) {
                    // Info circle with "i".
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawCircle(w * 0.50f, h * 0.50f, w * 0.36f, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(w * 0.50f, h * 0.32f, w * 0.07f, paint);
                    canvas.drawRoundRect(w * 0.43f, h * 0.42f, w * 0.57f, h * 0.72f,
                            w * 0.06f, w * 0.06f, paint);
                } else if (kind == ICON_SETTINGS) {
                    // Classic gear silhouette (8 teeth) + hub hole.
                    final float cx = w * 0.50f;
                    final float cy = h * 0.50f;
                    final float rOuter = Math.min(w, h) * 0.46f;
                    final float rRoot = rOuter * 0.70f;
                    final float rHole = rOuter * 0.26f;
                    path.reset();
                    final int teeth = 8;
                    final int steps = teeth * 4;
                    for (int i = 0; i < steps; i++) {
                        double a = Math.PI * 2 * i / steps - Math.PI / steps;
                        int phase = i % 4;
                        float r = (phase == 0 || phase == 1) ? rOuter : rRoot;
                        float x = cx + (float) (Math.cos(a) * r);
                        float y = cy + (float) (Math.sin(a) * r);
                        if (i == 0) path.moveTo(x, y);
                        else path.lineTo(x, y);
                    }
                    path.close();
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawPath(path, paint);
                    canvas.drawCircle(cx, cy, rHole, paint);
                } else {
                    float ax = w * 0.26f, ay = h * 0.30f;
                    float bx = w * 0.74f, by = h * 0.30f;
                    float cx = w * 0.50f, cy = h * 0.74f;
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(ax, ay, bx, by, paint);
                    canvas.drawLine(ax, ay, cx, cy, paint);
                    canvas.drawLine(bx, by, cx, cy, paint);
                    paint.setStyle(Paint.Style.FILL);
                    float r = w * 0.11f;
                    canvas.drawCircle(ax, ay, r, paint);
                    canvas.drawCircle(bx, by, r, paint);
                    canvas.drawCircle(cx, cy, r, paint);
                }
            }

            @Override
            public void setAlpha(int alpha) {
                paint.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(ColorFilter colorFilter) {
                paint.setColorFilter(colorFilter);
            }

            @Override
            public int getOpacity() {
                return PixelFormat.TRANSLUCENT;
            }

            @Override
            public int getIntrinsicWidth() {
                return dp(22);
            }

            @Override
            public int getIntrinsicHeight() {
                return dp(22);
            }
        };
    }

    private int sideNavWidth() {
        return dp(80);
    }

    /** Width available to the thumbnail grid (screen minus sidebar and padding). */
    private int browseContentWidth() {
        int screen = getResources().getDisplayMetrics().widthPixels;
        int w = screen - sideNavWidth() - dp(6) * 2 - dp(8);
        return Math.max(dp(240), w);
    }

    /** Toolbar buttons (上级 / 刷新 / 添加) at half the previous 96×44 size. */
    private LinearLayout.LayoutParams toolbarButtonLp(boolean leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(22));
        if (leftMargin) lp.leftMargin = dp(6);
        return lp;
    }

    private void compactToolbarButton(Button b) {
        b.setTextSize(11);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(2), 0, dp(2), 0);
        b.setIncludeFontPadding(false);
    }

    private Button makeButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        return b;
    }

    private void setMode(int mode) {
        exitSelectMode(false);
        mMode = mode;
        if (mode == MODE_FAV) {
            mFavSection = FAV_ROOT;
        }
        updateSideTabs();
        // Favorites may include SMB paths; bind Wi‑Fi and reconnect if needed
        // (favorite keys store share/path only — session is not kept across cold start).
        if (mode == MODE_SMB || mode == MODE_FAV || mode == MODE_SHORTS) {
            SmbNetwork.bindProcessToWifi(this);
            if (mode == MODE_FAV) {
                prefetchSmbForFavorites();
            } else if (mode == MODE_SHORTS) {
                prefetchSmbForShorts();
            }
        } else {
            SmbNetwork.clearProcessBind(this);
        }
        // Settings / About are not folder locations — keep last browse path on disk.
        if (mode != MODE_ABOUT && mode != MODE_SETTINGS) {
            saveBrowseState();
        }
        reload();
    }

    private void updateSideTabs() {
        boolean onPrimary = mMode == MODE_LOCAL && isPrimaryVolume();
        styleTab(mTabLocal, onPrimary);
        styleTab(mTabSmb, mMode == MODE_SMB);
        styleTab(mTabFav, mMode == MODE_FAV);
        styleTab(mTabShorts, mMode == MODE_SHORTS);
        styleTab(mTabSettings, mMode == MODE_SETTINGS);
        styleTab(mTabAbout, mMode == MODE_ABOUT);
        for (Button b : mUsbButtons) {
            Object tag = b.getTag();
            boolean on = false;
            if (mMode == MODE_LOCAL && tag instanceof ExtVolume && mLocalRoot != null) {
                on = samePath(((ExtVolume) tag).root, mLocalRoot);
            }
            styleTab(b, on);
        }
        updateBrowseChrome();
    }

    /** Toolbar buttons that only apply while browsing folders. */
    private void updateBrowseChrome() {
        boolean pane = mMode == MODE_ABOUT || mMode == MODE_SETTINGS;
        boolean shorts = mMode == MODE_SHORTS;
        int browseVis = (pane || shorts) ? View.GONE : View.VISIBLE;
        if (mUpBtn != null) mUpBtn.setVisibility(browseVis);
        if (mRefreshBtn != null) mRefreshBtn.setVisibility(pane ? View.GONE : View.VISIBLE);
        if (mSortBtn != null) mSortBtn.setVisibility(browseVis);
        if (mAddHostBtn != null) {
            mAddHostBtn.setVisibility(!pane && !shorts && mMode == MODE_SMB && mSmbHost == null
                    ? View.VISIBLE : View.GONE);
        }
        if (pane || shorts) {
            if (mSelectBtn != null) mSelectBtn.setVisibility(View.GONE);
            if (mDeleteBtn != null) mDeleteBtn.setVisibility(View.GONE);
            if (mCancelSelectBtn != null) mCancelSelectBtn.setVisibility(View.GONE);
        }
    }

    private void refreshLang() {
        L = AppLang.of(this);
        mNameCollator = Collator.getInstance(L.isZh() ? Locale.CHINA : Locale.US);
        mNameCollator.setStrength(Collator.PRIMARY);
    }

    /** Update fixed chrome labels after language change. */
    private void applyChromeLabels() {
        if (mTabLocal != null) mTabLocal.setText(L.navLocal());
        if (mTabSmb != null) mTabSmb.setText(L.navSmb());
        if (mTabFav != null) mTabFav.setText(L.navFav());
        if (mTabShorts != null) mTabShorts.setText(L.navShorts());
        if (mTabSettings != null) mTabSettings.setText(L.navSettings());
        if (mTabAbout != null) mTabAbout.setText(L.navAbout());
        if (mUpBtn != null) mUpBtn.setText(L.up());
        if (mSortBtn != null) mSortBtn.setText(L.sort());
        if (mRefreshBtn != null) mRefreshBtn.setText(L.refresh());
        if (mSelectBtn != null) mSelectBtn.setText(L.select());
        if (mCancelSelectBtn != null) mCancelSelectBtn.setText(L.cancel());
        if (mAddHostBtn != null) mAddHostBtn.setText(L.add());
        if (mDeleteBtn != null && !mSelecting) mDeleteBtn.setText(L.delete());
    }

    private void styleTab(Button b, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(on ? 0xFF1A73E8 : 0xFF2A2A36);
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
    }

    /** Render packaged user guide into the right-hand browse pane. */
    private void showAboutGuide() {
        String asset = L.isZh() ? USER_GUIDE_ASSET_ZH : USER_GUIDE_ASSET_EN;
        String md = loadAssetText(asset);
        if (md == null || md.trim().isEmpty()) {
            md = loadAssetText(USER_GUIDE_ASSET_ZH);
        }
        String ver = "?";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        mPathView.setText(L.aboutTitle());
        mStatus.setText("MemoVR Player  v" + ver);
        mFileList.removeAllViews();
        if (md == null || md.trim().isEmpty()) {
            TextView err = guideTextView(L.guideLoadFailed(), 13, false);
            err.setTextColor(0xFFFF8A80);
            mFileList.addView(err);
            return;
        }
        appendGuideViews(mFileList, md);
        updateManageButtons();
    }

    /** Settings pane: language row with label + dropdown. */
    private void showSettings() {
        mPathView.setText(L.settingsTitle());
        mStatus.setText("MemoVR Player");
        mFileList.removeAllViews();
        mRebuildBtn = null;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF1A1A24);
        cardBg.setCornerRadius(dp(12));
        cardBg.setStroke(dp(1), 0xFF2A2A36);
        card.setBackground(cardBg);
        card.setPadding(dp(16), dp(14), dp(12), dp(14));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(8);
        card.setLayoutParams(cardLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout labelCol = new LinearLayout(this);
        labelCol.setOrientation(LinearLayout.VERTICAL);
        TextView langTitle = new TextView(this);
        langTitle.setText(L.language());
        langTitle.setTextColor(0xFFE8EAED);
        langTitle.setTextSize(15);
        langTitle.setTypeface(Typeface.DEFAULT_BOLD);
        labelCol.addView(langTitle);
        TextView langHint = new TextView(this);
        langHint.setText(L.languageHint());
        langHint.setTextColor(0xFF9AA0A6);
        langHint.setTextSize(12);
        langHint.setPadding(0, dp(2), 0, 0);
        labelCol.addView(langHint);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.rightMargin = dp(12);
        row.addView(labelCol, labelLp);

        final String[] langs = {AppLang.EN, AppLang.ZH};
        final String[] labels = {L.langEnglish(), L.langChinese()};
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, labels) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = new TextView(LauncherActivity.this);
                tv.setText(getItem(position));
                tv.setTextColor(0xFFE8EAED);
                tv.setTextSize(14);
                tv.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                tv.setPadding(dp(8), dp(8), dp(4), dp(8));
                tv.setMinWidth(dp(96));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = new TextView(LauncherActivity.this);
                tv.setText(getItem(position));
                boolean on = position == spinner.getSelectedItemPosition();
                tv.setTextColor(on ? 0xFFFFFFFF : 0xFFE8EAED);
                tv.setBackgroundColor(on ? 0xFF1A73E8 : 0xFF1E1E28);
                tv.setTextSize(15);
                tv.setPadding(dp(16), dp(14), dp(16), dp(14));
                tv.setMinWidth(dp(140));
                return tv;
            }
        };
        spinner.setAdapter(adapter);
        GradientDrawable spBg = new GradientDrawable();
        spBg.setColor(0xFF2A2A36);
        spBg.setCornerRadius(dp(8));
        spinner.setBackground(spBg);
        spinner.setPadding(dp(4), dp(2), dp(4), dp(2));
        spinner.setPopupBackgroundDrawable(new GradientDrawable() {{
            setColor(0xFF1E1E28);
            setCornerRadius(dp(8));
            setStroke(dp(1), 0xFF2A2A36);
        }});
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spinner.setLayoutParams(spLp);

        String cur = AppLang.get(this);
        int sel = AppLang.ZH.equals(cur) ? 1 : 0;
        // Ignore selection events from setAdapter/setSelection/layout. The old
        // "skip first callback" flag breaks ZH→EN: after rebuild to Chinese,
        // the next user pick of English is the first callback and gets dropped.
        final boolean[] ignoreSel = {true};
        spinner.setSelection(sel, false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (ignoreSel[0]) return;
                if (position < 0 || position >= langs.length) return;
                String next = langs[position];
                if (next.equals(AppLang.get(LauncherActivity.this))) return;
                AppLang.set(LauncherActivity.this, next);
                refreshLang();
                applyChromeLabels();
                updateSideTabs();
                showSettings();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        spinner.post(() -> ignoreSel[0] = false);
        row.addView(spinner);
        card.addView(row);
        mFileList.addView(card);

        // Slow-mo frame interpolation algorithm.
        LinearLayout fiCard = new LinearLayout(this);
        fiCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable fiCardBg = new GradientDrawable();
        fiCardBg.setColor(0xFF1A1A24);
        fiCardBg.setCornerRadius(dp(12));
        fiCardBg.setStroke(dp(1), 0xFF2A2A36);
        fiCard.setBackground(fiCardBg);
        fiCard.setPadding(dp(16), dp(14), dp(12), dp(14));
        LinearLayout.LayoutParams fiCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fiCardLp.topMargin = dp(10);
        fiCard.setLayoutParams(fiCardLp);

        LinearLayout fiRow = new LinearLayout(this);
        fiRow.setOrientation(LinearLayout.HORIZONTAL);
        fiRow.setGravity(Gravity.CENTER_VERTICAL);
        fiRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout fiLabelCol = new LinearLayout(this);
        fiLabelCol.setOrientation(LinearLayout.VERTICAL);
        TextView fiTitle = new TextView(this);
        fiTitle.setText(L.slowMoFi());
        fiTitle.setTextColor(0xFFE8EAED);
        fiTitle.setTextSize(15);
        fiTitle.setTypeface(Typeface.DEFAULT_BOLD);
        fiLabelCol.addView(fiTitle);
        TextView fiHint = new TextView(this);
        fiHint.setText(L.slowMoFiHint());
        fiHint.setTextColor(0xFF9AA0A6);
        fiHint.setTextSize(12);
        fiHint.setPadding(0, dp(2), 0, 0);
        fiLabelCol.addView(fiHint);
        LinearLayout.LayoutParams fiLabelLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fiLabelLp.rightMargin = dp(12);
        fiRow.addView(fiLabelCol, fiLabelLp);

        final String[] fiIds = {VideoPrefs.FI_OFF, VideoPrefs.FI_CROSSFADE};
        final String[] fiLabels = {L.slowMoFiOff(), L.slowMoFiCrossfade()};
        Spinner fiSpinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        ArrayAdapter<String> fiAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, fiLabels) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = new TextView(LauncherActivity.this);
                tv.setText(getItem(position));
                tv.setTextColor(0xFFE8EAED);
                tv.setTextSize(14);
                tv.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                tv.setPadding(dp(8), dp(8), dp(4), dp(8));
                tv.setMinWidth(dp(120));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = new TextView(LauncherActivity.this);
                tv.setText(getItem(position));
                boolean on = position == fiSpinner.getSelectedItemPosition();
                tv.setTextColor(on ? 0xFFFFFFFF : 0xFFE8EAED);
                tv.setBackgroundColor(on ? 0xFF1A73E8 : 0xFF1E1E28);
                tv.setTextSize(15);
                tv.setPadding(dp(16), dp(14), dp(16), dp(14));
                tv.setMinWidth(dp(160));
                return tv;
            }
        };
        fiSpinner.setAdapter(fiAdapter);
        GradientDrawable fiSpBg = new GradientDrawable();
        fiSpBg.setColor(0xFF2A2A36);
        fiSpBg.setCornerRadius(dp(8));
        fiSpinner.setBackground(fiSpBg);
        fiSpinner.setPadding(dp(4), dp(2), dp(4), dp(2));
        fiSpinner.setPopupBackgroundDrawable(new GradientDrawable() {{
            setColor(0xFF1E1E28);
            setCornerRadius(dp(8));
            setStroke(dp(1), 0xFF2A2A36);
        }});
        String fiCur = VideoPrefs.loadSlowMoFi(this);
        int fiSel = VideoPrefs.FI_OFF.equals(fiCur) ? 0 : 1;
        final boolean[] fiIgnore = {true};
        fiSpinner.setSelection(fiSel, false);
        fiSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (fiIgnore[0]) return;
                if (position < 0 || position >= fiIds.length) return;
                String next = fiIds[position];
                if (next.equals(VideoPrefs.loadSlowMoFi(LauncherActivity.this))) return;
                VideoPrefs.saveSlowMoFi(LauncherActivity.this, next);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        fiSpinner.post(() -> fiIgnore[0] = false);
        fiRow.addView(fiSpinner);
        fiCard.addView(fiRow);
        mFileList.addView(fiCard);

        // Shorts index: videos are identified by content UID, so a moved file needs a rescan.
        LinearLayout idxCard = new LinearLayout(this);
        idxCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable idxCardBg = new GradientDrawable();
        idxCardBg.setColor(0xFF1A1A24);
        idxCardBg.setCornerRadius(dp(12));
        idxCardBg.setStroke(dp(1), 0xFF2A2A36);
        idxCard.setBackground(idxCardBg);
        idxCard.setPadding(dp(16), dp(14), dp(12), dp(14));
        LinearLayout.LayoutParams idxCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        idxCardLp.topMargin = dp(10);
        idxCard.setLayoutParams(idxCardLp);

        LinearLayout idxRow = new LinearLayout(this);
        idxRow.setOrientation(LinearLayout.HORIZONTAL);
        idxRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout idxLabelCol = new LinearLayout(this);
        idxLabelCol.setOrientation(LinearLayout.VERTICAL);
        TextView idxTitle = new TextView(this);
        idxTitle.setText(L.rebuildIndex());
        idxTitle.setTextColor(0xFFE8EAED);
        idxTitle.setTextSize(15);
        idxTitle.setTypeface(Typeface.DEFAULT_BOLD);
        idxLabelCol.addView(idxTitle);
        TextView idxHint = new TextView(this);
        idxHint.setText(L.rebuildIndexHint());
        idxHint.setTextColor(0xFF9AA0A6);
        idxHint.setTextSize(12);
        idxHint.setPadding(0, dp(2), 0, 0);
        idxLabelCol.addView(idxHint);
        LinearLayout.LayoutParams idxLabelLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        idxLabelLp.rightMargin = dp(12);
        idxRow.addView(idxLabelCol, idxLabelLp);

        mRebuildBtn = makeButton(L.rebuildIndexButton(), 0xFF1A73E8);
        mRebuildBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        mRebuildBtn.setEnabled(!mIndexRebuilding);
        mRebuildBtn.setOnClickListener(v -> confirmRebuildIndex());
        idxRow.addView(mRebuildBtn);
        idxCard.addView(idxRow);
        mFileList.addView(idxCard);

        updateManageButtons();
    }

    /** Settings → rebuild: scan logged-in SMB shares and re-associate shorts by UID. */
    private void confirmRebuildIndex() {
        if (mIndexRebuilding) {
            Toast.makeText(this, L.rebuildIndexRunning(), Toast.LENGTH_SHORT).show();
            return;
        }
        if (ShortsStore.listAll(this).isEmpty()) {
            Toast.makeText(this, L.emptyShorts(), Toast.LENGTH_LONG).show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(L.rebuildIndex())
                .setMessage(L.rebuildIndexConfirm())
                .setPositiveButton(L.rebuildIndexButton(), (d, w) -> rebuildIndex())
                .setNegativeButton(L.cancel(), null)
                .show();
    }

    private void rebuildIndex() {
        if (mIndexRebuilding) return;
        final List<ShortsStore.Group> groups = ShortsStore.listAll(this);
        if (groups.isEmpty()) return;
        final java.util.Set<String> known = new LinkedHashSet<>();
        for (ShortsStore.Group g : groups) known.add(g.uid);

        List<String> checkHosts = new ArrayList<>(SmbDiscovery.rememberedHosts(getPrefs()));
        checkHosts.removeIf(h -> h == null || !SmbCredentials.has(getPrefs(), h));
        if (checkHosts.isEmpty()) {
            Toast.makeText(this, L.rebuildIndexNoHosts(), Toast.LENGTH_LONG).show();
        }

        mIndexRebuilding = true;
        if (mRebuildBtn != null) mRebuildBtn.setEnabled(false);
        mStatus.setText(L.rebuildIndexRunning());

        mRebuildIo.execute(() -> {
            int scanned = 0;
            int updated = 0;
            final java.util.Set<String> found = new LinkedHashSet<>();
            String error = null;
            long lastUi = 0L;

            try {
                List<String> hosts = new ArrayList<>(SmbDiscovery.rememberedHosts(getPrefs()));
                hosts.removeIf(h -> h == null || !SmbCredentials.has(getPrefs(), h));
                final int maxVideos = 20000;
                boolean stop = false;

                for (String host : hosts) {
                    if (stop) break;
                    try {
                        ensureSmbConnected(host);
                    } catch (Exception e) {
                        android.util.Log.w("OsvShorts", "rebuild connect " + host + ": " + e.getMessage());
                        continue;
                    }
                    final String hostName = SmbRepository.get().getHost();
                    List<BrowserEntry> shares;
                    try {
                        shares = SmbRepository.get().listShares();
                    } catch (Exception e) {
                        android.util.Log.w("OsvShorts", "rebuild shares " + host + ": " + e.getMessage());
                        continue;
                    }
                    for (BrowserEntry share : shares) {
                        if (stop) break;
                        ArrayList<ScanDir> queue = new ArrayList<>();
                        queue.add(new ScanDir("", 0));
                        for (int qi = 0; qi < queue.size() && !stop; qi++) {
                            ScanDir dir = queue.get(qi);
                            List<BrowserEntry> entries;
                            try {
                                entries = SmbRepository.get().list(share.path, dir.relative);
                            } catch (Exception e) {
                                continue;
                            }
                            for (BrowserEntry e : entries) {
                                if (scanned >= maxVideos) {
                                    stop = true;
                                    break;
                                }
                                if (e.kind == BrowserEntry.Kind.DIR) {
                                    if (dir.depth < 6 && !skipIndexDir(e.name)) {
                                        String rel = dir.relative.isEmpty()
                                                ? e.name : dir.relative + "/" + e.name;
                                        queue.add(new ScanDir(rel, dir.depth + 1));
                                    }
                                    continue;
                                }
                                if (!e.isVideo()) continue;
                                scanned++;
                                String pathKey = ShortsStore.prefsKey(true, e.path, e.size);
                                String uid = ShortsStore.cachedUid(LauncherActivity.this, pathKey);
                                if (uid == null) {
                                    uid = ShortsStore.uidForSmbPath(LauncherActivity.this, e.path, e.size);
                                }
                                if (uid != null && known.contains(uid)) {
                                    ShortsStore.updateLocation(LauncherActivity.this, uid, e.path, true,
                                            e.size, e.name, hostName);
                                    if (found.add(uid)) updated++;
                                }
                                long now = System.currentTimeMillis();
                                if (now - lastUi > 250L) {
                                    lastUi = now;
                                    final int s0 = scanned, u0 = updated;
                                    runOnUiThread(() -> mStatus.setText(L.rebuildIndexProgress(s0, u0)));
                                }
                            }
                        }
                    }
                }

                // Local clips: the video usually just moved inside its folder (or was renamed).
                for (ShortsStore.Group g : groups) {
                    if (g.smb || found.contains(g.uid)) continue;
                    if (g.path != null && new File(g.path).isFile()) {
                        found.add(g.uid);
                        continue;
                    }
                    File parent = g.path == null ? null : new File(g.path).getParentFile();
                    if (parent == null || !parent.isDirectory()) continue;
                    File[] kids = parent.listFiles();
                    if (kids == null) continue;
                    for (File kid : kids) {
                        if (!kid.isFile()) continue;
                        String lower = kid.getName().toLowerCase(Locale.US);
                        if (!lower.endsWith(".osv") && !lower.endsWith(".mp4")) continue;
                        scanned++;
                        String pathKey = ShortsStore.prefsKey(false, kid.getAbsolutePath(), kid.length());
                        String uid = ShortsStore.cachedUid(LauncherActivity.this, pathKey);
                        if (uid == null) {
                            uid = ShortsStore.uidForLocalPath(LauncherActivity.this,
                                    kid.getAbsolutePath(), kid.length());
                        }
                        if (uid != null && known.contains(uid)) {
                            ShortsStore.updateLocation(LauncherActivity.this, uid,
                                    kid.getAbsolutePath(), false, kid.length(), kid.getName(), null);
                            if (found.add(uid)) updated++;
                        }
                    }
                }
            } catch (Exception e) {
                error = e.getMessage();
                android.util.Log.w("OsvShorts", "rebuild failed", e);
            }

            int missing = 0;
            for (ShortsStore.Group g : groups) {
                if (!found.contains(g.uid)) missing++;
            }
            final int scannedF = scanned;
            final int updatedF = updated;
            final int missingF = missing;
            final String errorF = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                mIndexRebuilding = false;
                if (mRebuildBtn != null) mRebuildBtn.setEnabled(true);
                if (errorF != null) {
                    mStatus.setText(L.rebuildIndexFailed(errorF));
                    Toast.makeText(this, L.rebuildIndexFailed(errorF), Toast.LENGTH_LONG).show();
                } else {
                    mStatus.setText(L.rebuildIndexDone(scannedF, updatedF, missingF).split("\n")[0]);
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(L.rebuildIndex())
                            .setMessage(L.rebuildIndexDone(scannedF, updatedF, missingF))
                            .setPositiveButton(L.ok(), null)
                            .show();
                }
                if (mMode == MODE_SHORTS) loadShorts();
            });
        });
    }

    private static final class ScanDir {
        final String relative;
        final int depth;

        ScanDir(String relative, int depth) {
            this.relative = relative;
            this.depth = depth;
        }
    }

    private static boolean skipIndexDir(String name) {
        if (name == null) return true;
        String n = name.toLowerCase(Locale.US);
        return n.equals("$recycle.bin") || n.equals("system volume information")
                || n.equals("recycler") || n.equals(".trashes") || n.startsWith("@");
    }

    private String loadAssetText(String assetName) {
        try (InputStream in = getAssets().open(assetName);
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            android.util.Log.w("OsvLauncher", "load asset " + assetName + ": " + e.getMessage());
            return null;
        }
    }

    /** Build headings / paragraphs / real tables into {@code parent}. */
    private void appendGuideViews(LinearLayout parent, String md) {
        String[] lines = md.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> tableRows = new ArrayList<>();
        for (String raw : lines) {
            String line = raw;
            if (line.startsWith("```")) continue;
            if (isMarkdownTableRow(line)) {
                tableRows.add(line);
                continue;
            }
            flushGuideTable(parent, tableRows);
            if (line.trim().equals("---")) {
                View rule = new View(this);
                rule.setBackgroundColor(0xFF2A2A36);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                lp.topMargin = dp(10);
                lp.bottomMargin = dp(10);
                parent.addView(rule, lp);
                continue;
            }
            if (line.trim().isEmpty()) {
                View spacer = new View(this);
                parent.addView(spacer, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));
                continue;
            }
            int heading = 0;
            String text = line;
            if (text.startsWith("### ")) {
                heading = 3;
                text = text.substring(4);
            } else if (text.startsWith("## ")) {
                heading = 2;
                text = text.substring(3);
            } else if (text.startsWith("# ")) {
                heading = 1;
                text = text.substring(2);
            } else if (text.startsWith("- ")) {
                text = "•  " + text.substring(2);
            }
            text = text.replace("**", "");
            if (heading == 1) {
                parent.addView(guideTextView(text, 18, true));
            } else if (heading == 2) {
                TextView tv = guideTextView(text, 15, true);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) tv.getLayoutParams();
                lp.topMargin = dp(14);
                parent.addView(tv);
            } else if (heading == 3) {
                TextView tv = guideTextView(text, 14, true);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) tv.getLayoutParams();
                lp.topMargin = dp(10);
                parent.addView(tv);
            } else {
                parent.addView(guideTextView(text, 13, false));
            }
        }
        flushGuideTable(parent, tableRows);
    }

    private TextView guideTextView(String text, int sp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFE8EAED);
        tv.setTextSize(sp);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setLineSpacing(dp(2), 1.12f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static boolean isMarkdownTableRow(String line) {
        String t = line.trim();
        return t.startsWith("|") && t.indexOf('|', 1) > 0;
    }

    private static boolean isMarkdownTableSeparator(String line) {
        String t = line.trim();
        if (!t.startsWith("|")) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c != '|' && c != '-' && c != ':' && c != ' ') return false;
        }
        return t.contains("-");
    }

    private static List<String> splitMarkdownTableCells(String line) {
        String t = line.trim();
        if (t.startsWith("|")) t = t.substring(1);
        if (t.endsWith("|")) t = t.substring(0, t.length() - 1);
        String[] parts = t.split("\\|", -1);
        List<String> cells = new ArrayList<>();
        for (String p : parts) {
            cells.add(p.trim().replace("**", ""));
        }
        return cells;
    }

    private void flushGuideTable(LinearLayout parent, List<String> rawRows) {
        if (rawRows.isEmpty()) return;
        List<List<String>> rows = new ArrayList<>();
        int colCount = 0;
        for (String raw : rawRows) {
            if (isMarkdownTableSeparator(raw)) continue;
            List<String> cells = splitMarkdownTableCells(raw);
            if (cells.isEmpty()) continue;
            rows.add(cells);
            colCount = Math.max(colCount, cells.size());
        }
        rawRows.clear();
        if (rows.isEmpty() || colCount <= 0) return;

        TableLayout table = new TableLayout(this);
        table.setStretchAllColumns(true);
        table.setShrinkAllColumns(true);
        GradientDrawable tableBg = new GradientDrawable();
        tableBg.setColor(0xFF1A1A24);
        tableBg.setCornerRadius(dp(8));
        tableBg.setStroke(dp(1), 0xFF2A2A36);
        table.setBackground(tableBg);
        table.setPadding(dp(2), dp(2), dp(2), dp(2));
        LinearLayout.LayoutParams tableLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tableLp.topMargin = dp(6);
        tableLp.bottomMargin = dp(12);

        for (int r = 0; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            TableRow tr = new TableRow(this);
            boolean header = (r == 0);
            for (int c = 0; c < colCount; c++) {
                String cell = c < cells.size() ? cells.get(c) : "";
                TextView tv = new TextView(this);
                tv.setText(cell);
                tv.setTextColor(header ? 0xFF8AB4F8 : 0xFFE8EAED);
                tv.setTextSize(12);
                if (header) tv.setTypeface(Typeface.DEFAULT_BOLD);
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                // First column narrower for label / action tables.
                float weight = (colCount == 2 && c == 0) ? 0.9f : 1.2f;
                TableRow.LayoutParams cellLp = new TableRow.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
                if (c > 0) {
                    cellLp.leftMargin = dp(1);
                }
                tr.addView(tv, cellLp);
            }
            if (header) {
                tr.setBackgroundColor(0xFF222230);
            } else if (r % 2 == 0) {
                tr.setBackgroundColor(0xFF16161E);
            }
            table.addView(tr);
        }
        parent.addView(table, tableLp);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private SharedPreferences getPrefs() {
        return getSharedPreferences("osv_launcher", MODE_PRIVATE);
    }

    /** Persist current browse location for next launch. */
    private void saveBrowseState() {
        getPrefs().edit()
                .putInt("browse_mode", mMode)
                .putString("browse_local_root",
                        mLocalRoot != null ? mLocalRoot.getAbsolutePath() : "")
                .putString("browse_local_dir",
                        mLocalDir != null ? mLocalDir.getAbsolutePath() : "")
                .putString("browse_smb_host", mSmbHost != null ? mSmbHost : "")
                .putString("browse_smb_path", mSmbPath != null ? mSmbPath : "")
                .putInt("browse_fav_section", mFavSection)
                .apply();
    }

    /**
     * Restore last browse location. Invalid local path → storage root;
     * SMB host/path kept for reload to validate (falls back on list failure).
     */
    private void restoreBrowseState() {
        SharedPreferences sp = getPrefs();
        int mode = sp.getInt("browse_mode", MODE_LOCAL);
        String rootPath = sp.getString("browse_local_root", "");
        String local = sp.getString("browse_local_dir", "");
        String host = sp.getString("browse_smb_host", "");
        String path = sp.getString("browse_smb_path", "");
        int favSection = sp.getInt("browse_fav_section", FAV_ROOT);

        File primary = primaryStorage();
        mLocalRoot = primary;
        if (rootPath != null && !rootPath.isEmpty()) {
            File r = new File(rootPath);
            if (r.isDirectory() && isKnownVolumeRoot(r)) {
                mLocalRoot = r;
            }
        }
        mLocalDir = mLocalRoot;
        if (local != null && !local.isEmpty()) {
            File f = new File(local);
            if (f.isDirectory() && pathUnder(f, mLocalRoot)) {
                mLocalDir = f;
            }
        }

        mSmbHost = null;
        mSmbPath = "";
        if (mode == MODE_SMB && host != null && !host.trim().isEmpty()) {
            mSmbHost = host.trim();
            mSmbPath = path != null ? path : "";
        }

        mFavSection = (favSection == FAV_VIDEOS || favSection == FAV_PHOTOS)
                ? favSection : FAV_ROOT;
        if (mode == MODE_FAV) {
            mMode = MODE_FAV;
        } else if (mode == MODE_SMB) {
            mMode = MODE_SMB;
        } else if (mode == MODE_SHORTS) {
            mMode = MODE_SHORTS;
        } else {
            mMode = MODE_LOCAL;
        }
        refreshUsbSideNav();
        updateSideTabs();
        if (mMode == MODE_SMB || mMode == MODE_FAV || mMode == MODE_SHORTS) {
            SmbNetwork.bindProcessToWifi(this);
            if (mMode == MODE_FAV) {
                prefetchSmbForFavorites();
            } else if (mMode == MODE_SHORTS) {
                prefetchSmbForShorts();
            }
        }
    }

    /** Pre-Android 11 only; Android 11+ uses {@link #needManageStoragePermission()}. */
    private boolean needStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED;
        }
        return false;
    }

    /**
     * Android 11+: all-files access for arbitrary folders, USB, non-MediaStore .osv,
     * and local delete. Required for current local browse/play behavior.
     */
    private boolean needManageStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            return !Environment.isExternalStorageManager();
        }
        return false;
    }

    private void promptManageStorage() {
        mStatus.setText(L.needAllFilesAccess());
        Toast.makeText(this, L.toastEnableAllFiles(), Toast.LENGTH_LONG).show();
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivityForResult(i, REQ_MANAGE_STORAGE);
        } catch (Exception e) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                startActivityForResult(i, REQ_MANAGE_STORAGE);
            } catch (Exception e2) {
                mStatus.setText(L.cannotOpenPermSettings());
                onReady();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (needManageStoragePermission()) {
            promptManageStorage();
        } else {
            onReady();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MANAGE_STORAGE) {
            if (needManageStoragePermission()) {
                mStatus.setText(L.stillNoAllFiles());
            }
            onReady();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Only restore the 2D browse window after a real exit from VR. The extra
        // onResume that fires while the XR session is still starting must NOT
        // bring it back, otherwise the browse window floats over the video on OS 6.
        if (VrActivity.returnedFromVr.getAndSet(false)) {
            showBrowseWindowAfterVr();
        }
        if (mThumbs != null) mThumbs.resumeAfterPlayback();
        refreshUsbSideNav();
        if (mDeferredDelete) return;
        if (consumePendingVrDelete()) return;
        final boolean reloadBrowse = VrActivity.pendingBrowseReload.getAndSet(false);
        if (consumePendingAdjacentPlay() || consumePendingShortLoopNext() || consumePendingPlayCurrent()) {
            return;
        }
        if (reloadBrowse) {
            removePendingDeletedFromPlaylists();
            reload();
            return;
        }
        // User may grant all-files access then return via Quest home / back.
        if (mPendingUri != null && !needStoragePermission() && !needManageStoragePermission()) {
            Uri pending = mPendingUri;
            mPendingUri = null;
            playUri(pending);
        }
    }

    private void onReady() {
        if (mPendingUri != null) {
            if (needManageStoragePermission()) {
                mStatus.setText(L.missingAllFiles());
                return;
            }
            playUri(mPendingUri);
            mPendingUri = null;
            return;
        }
        restoreBrowseState();
        if (consumeShowAboutAfterUpdate()) {
            setMode(MODE_ABOUT);
        } else {
            reload();
        }
    }

    private int currentVersionCode() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                return (int) getPackageManager()
                        .getPackageInfo(getPackageName(), 0).getLongVersionCode();
            }
            //noinspection deprecation
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * True once per app versionCode (fresh install or upgrade). Marks the version as
     * seen so later launches restore the last browse location instead.
     */
    private boolean consumeShowAboutAfterUpdate() {
        int ver = currentVersionCode();
        if (ver <= 0) return false;
        SharedPreferences sp = getPrefs();
        if (sp.getInt(PREF_LAST_SEEN_VERSION, 0) == ver) return false;
        sp.edit().putInt(PREF_LAST_SEEN_VERSION, ver).apply();
        return true;
    }

    private void goUp() {
        exitSelectMode(false);
        if (mMode == MODE_SHORTS) {
            mStatus.setText(L.shortsTitle());
            return;
        }
        if (mMode == MODE_FAV) {
            if (mFavSection != FAV_ROOT) {
                mFavSection = FAV_ROOT;
                saveBrowseState();
                reload();
            } else {
                mStatus.setText(L.atFavorites());
            }
            return;
        }
        if (mMode == MODE_LOCAL) {
            File root = mLocalRoot != null ? mLocalRoot : primaryStorage();
            File parent = mLocalDir != null ? mLocalDir.getParentFile() : null;
            if (parent != null && parent.exists() && pathUnder(parent, root) && !isLocalRoot()) {
                mLocalDir = parent;
            } else {
                mLocalDir = root;
                mStatus.setText(isPrimaryVolume() ? L.atStorageRoot() : L.atExternalRoot());
            }
            saveBrowseState();
            reload();
            return;
        }
        // SMB navigation
        if (mSmbHost == null) {
            mStatus.setText(L.atLanHosts());
            return;
        }
        if (mSmbPath == null || mSmbPath.isEmpty()) {
            // leave host → back to scan list. Disconnect on the IO thread so a
            // folder-mosaic listing cannot freeze Back on the UI thread.
            mSmbHost = null;
            mAddHostBtn.setVisibility(View.VISIBLE);
            saveBrowseState();
            mIo.execute(() -> {
                try {
                    SmbRepository.get().disconnect();
                } catch (Exception ignored) {
                }
            });
            reload();
            return;
        }
        SmbRepository.Parsed p = SmbRepository.parse(mSmbPath);
        if (p.relative.isEmpty()) {
            // leave share → share list
            mSmbPath = "";
            saveBrowseState();
            reload();
            return;
        }
        int idx = p.relative.lastIndexOf('/');
        mSmbPath = idx < 0 ? p.share : (p.share + "/" + p.relative.substring(0, idx));
        saveBrowseState();
        reload();
    }

    private boolean isLocalRoot() {
        File root = mLocalRoot != null ? mLocalRoot : primaryStorage();
        if (mLocalDir == null || root == null) return true;
        return samePath(mLocalDir, root);
    }

    /** Browser top: local storage root, SMB host scan list, or favorites root. */
    private boolean isBrowserRoot() {
        if (mMode == MODE_ABOUT || mMode == MODE_SETTINGS || mMode == MODE_SHORTS) return true;
        if (mMode == MODE_FAV) return mFavSection == FAV_ROOT;
        if (mMode == MODE_LOCAL) return isLocalRoot();
        return mSmbHost == null;
    }

    /**
     * B / Back: go up one level. At browser root → confirm before exiting the app.
     * (While playing, native B already returns to this launcher via VrActivity.)
     */
    private void handleBackNavigation() {
        if (mSelecting) {
            exitSelectMode(true);
            return;
        }
        if (isBrowserRoot()) {
            confirmExitApp();
        } else {
            goUp();
        }
    }

    private void confirmExitApp() {
        new android.app.AlertDialog.Builder(this)
                .setTitle(L.exitTitle())
                .setMessage(L.exitMessage())
                .setPositiveButton(L.yes(), (d, w) -> exitApp())
                .setNegativeButton(L.no(), null)
                .setCancelable(true)
                .show();
    }

    private void exitApp() {
        saveBrowseState();
        try {
            SmbStreamingSession.releaseCurrent();
        } catch (Exception ignored) {
        }
        mIo.execute(() -> {
            try {
                SmbRepository.get().disconnect();
            } catch (Exception ignored) {
            }
        });
        try {
            if (mSmbCache != null) mSmbCache.clearAll();
        } catch (Exception ignored) {
        }
        finishAffinity();
    }

    @Override
    public void onBackPressed() {
        handleBackNavigation();
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        // Pico right-controller B often arrives as BUTTON_B in 2D UI
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B
                || keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            handleBackNavigation();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onPause() {
        saveBrowseState();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        saveBrowseState();
        unregisterStorageReceiver();
        if (isFinishing()) {
            mRebuildIo.shutdownNow();
            if (mHandoffSmbToVr) {
                // Playback fd/session was handed to VrActivity; it owns the release.
                // Releasing here races with native setDataSourceFd() and blacks out.
                android.util.Log.i("OsvLauncher", "onDestroy: SMB session handed to VR, skip releaseCurrent");
            } else {
                try {
                    SmbStreamingSession.releaseCurrent();
                } catch (Exception ignored) {
                }
                try {
                    if (mSmbCache != null) mSmbCache.clearAll();
                } catch (Exception ignored) {
                }
            }
        }
        super.onDestroy();
    }

    private void registerStorageReceiver() {
        if (mStorageReceiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_MEDIA_MOUNTED);
        f.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        f.addAction(Intent.ACTION_MEDIA_EJECT);
        f.addAction(Intent.ACTION_MEDIA_REMOVED);
        f.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        f.addDataScheme("file");
        try {
            registerReceiver(mStorageReceiver, f);
            mStorageReceiverRegistered = true;
        } catch (Exception e) {
            android.util.Log.w("OsvLauncher", "storage receiver: " + e.getMessage());
        }
    }

    private void unregisterStorageReceiver() {
        if (!mStorageReceiverRegistered) return;
        try {
            unregisterReceiver(mStorageReceiver);
        } catch (Exception ignored) {
        }
        mStorageReceiverRegistered = false;
    }

    private File primaryStorage() {
        File f = Environment.getExternalStorageDirectory();
        return f != null ? f : new File("/storage/emulated/0");
    }

    private static boolean samePath(File a, File b) {
        if (a == null || b == null) return false;
        return a.getAbsolutePath().equals(b.getAbsolutePath());
    }

    private static boolean pathUnder(File child, File root) {
        if (child == null || root == null) return false;
        String c = child.getAbsolutePath();
        String r = root.getAbsolutePath();
        if (c.equals(r)) return true;
        if (!r.endsWith("/")) r = r + "/";
        return c.startsWith(r);
    }

    private boolean isPrimaryVolume() {
        return samePath(mLocalRoot != null ? mLocalRoot : primaryStorage(), primaryStorage());
    }

    private boolean isKnownVolumeRoot(File f) {
        if (f == null) return false;
        if (samePath(f, primaryStorage())) return true;
        for (ExtVolume v : listRemovableVolumes()) {
            if (samePath(f, v.root)) return true;
        }
        return false;
    }

    private List<ExtVolume> listRemovableVolumes() {
        List<ExtVolume> out = new ArrayList<>();
        StorageManager sm = getSystemService(StorageManager.class);
        if (sm == null) return out;
        File primary = primaryStorage();
        try {
            for (StorageVolume v : sm.getStorageVolumes()) {
                if (v == null || v.isPrimary()) continue;
                if (!Environment.MEDIA_MOUNTED.equals(v.getState())
                        && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(v.getState())) {
                    continue;
                }
                File dir = volumeDirectory(v);
                if (dir == null || !dir.isDirectory() || samePath(dir, primary)) continue;
                String label = v.getDescription(this);
                if (label == null || label.trim().isEmpty()) {
                    label = v.isRemovable() ? L.usbLabel() : L.externalStorage();
                } else {
                    label = label.trim();
                }
                String id = v.getUuid();
                if (id == null || id.isEmpty()) id = dir.getAbsolutePath();
                out.add(new ExtVolume(id, label, dir));
            }
        } catch (Exception e) {
            android.util.Log.w("OsvLauncher", "list volumes: " + e.getMessage());
        }
        return out;
    }

    private static File volumeDirectory(StorageVolume volume) {
        if (volume == null) return null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                File d = volume.getDirectory();
                if (d != null) return d;
            } catch (Exception ignored) {
            }
        }
        try {
            Method m = StorageVolume.class.getMethod("getPath");
            Object p = m.invoke(volume);
            if (p instanceof String && !((String) p).isEmpty()) {
                return new File((String) p);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void openUsbVolume(ExtVolume vol) {
        if (vol == null || vol.root == null || !vol.root.isDirectory()) {
            Toast.makeText(this, L.extStorageUnavailable(), Toast.LENGTH_SHORT).show();
            refreshUsbSideNav();
            return;
        }
        exitSelectMode(false);
        mLocalRoot = vol.root;
        mLocalDir = vol.root;
        mMode = MODE_LOCAL;
        SmbNetwork.clearProcessBind(this);
        saveBrowseState();
        updateSideTabs();
        reload();
    }

    private void refreshUsbSideNav() {
        if (mUsbTabsHost == null) return;
        List<ExtVolume> vols = listRemovableVolumes();
        mUsbTabsHost.removeAllViews();
        mUsbButtons.clear();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        for (ExtVolume vol : vols) {
            Button b = makeSideNav(vol.label, ICON_USB, false);
            b.setLayoutParams(lp);
            b.setMaxLines(2);
            b.setEllipsize(android.text.TextUtils.TruncateAt.END);
            b.setTag(vol);
            final ExtVolume captured = vol;
            b.setOnClickListener(v -> openUsbVolume(captured));
            mUsbTabsHost.addView(b);
            mUsbButtons.add(b);
        }
        // Current USB root went away while browsing it.
        if (mMode == MODE_LOCAL && mLocalRoot != null && !isPrimaryVolume()) {
            boolean still = false;
            for (ExtVolume vol : vols) {
                if (samePath(vol.root, mLocalRoot)) {
                    still = true;
                    break;
                }
            }
            if (!still || !mLocalRoot.isDirectory()) {
                Toast.makeText(this, L.extStorageGone(), Toast.LENGTH_SHORT).show();
                mLocalRoot = primaryStorage();
                mLocalDir = mLocalRoot;
                saveBrowseState();
                if (!needStoragePermission()) {
                    reload();
                }
            }
        }
        updateSideTabs();
    }

    private void promptAddHost() {
        EditText hostEdit = makeEdit("", L.hostIpHint());
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle(L.addSmbTitle())
                .setView(hostEdit)
                .setPositiveButton(L.open(), (d, w) -> {
                    String host = hostEdit.getText().toString().trim();
                    if (!host.isEmpty()) openSmbHost(host);
                })
                .setNegativeButton(L.cancel(), null)
                .create();
        dialog.show();
    }

    private void promptCredentials(String host, Runnable onSaved) {
        SharedPreferences sp = getPrefs();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, 0);
        EditText user = makeEdit(SmbCredentials.user(sp, host), L.username());
        EditText pass = makeEdit(SmbCredentials.pass(sp, host), L.password());
        pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView tip = new TextView(this);
        tip.setText(L.credTip());
        tip.setTextColor(0xFF9AA0A6);
        tip.setTextSize(13);
        tip.setPadding(0, 0, 0, dp(8));
        box.addView(tip);
        box.addView(user);
        box.addView(pass);
        new android.app.AlertDialog.Builder(this)
                .setTitle(L.connectHostTitle(host))
                .setView(box)
                .setPositiveButton(L.connect(), (d, w) -> {
                    SmbCredentials.save(sp, host,
                            user.getText().toString().trim(),
                            pass.getText().toString());
                    if (onSaved != null) onSaved.run();
                })
                .setNegativeButton(L.cancel(), null)
                .show();
    }

    private void openSmbHost(String host) {
        SharedPreferences sp = getPrefs();
        Runnable connect = () -> connectAndShowShares(host);
        if (!SmbCredentials.has(sp, host)) {
            promptCredentials(host, connect);
        } else {
            connect.run();
        }
    }

    private void connectAndShowShares(String host) {
        SharedPreferences sp = getPrefs();
        final String user = SmbCredentials.user(sp, host);
        final String pass = SmbCredentials.pass(sp, host);
        mStatus.setText(L.connecting(host));
        mIo.execute(() -> {
            try {
                SmbNetwork.bindProcessToWifi(this);
                SmbRepository.get().connect(host, user, pass, "");
                // Persist / refresh so the next scan still knows this account.
                if (!SmbCredentials.has(sp, host)) {
                    SmbCredentials.save(sp, host, user, pass);
                } else {
                    SmbCredentials.markUsed(sp, host);
                }
                List<BrowserEntry> shares = SmbRepository.get().listShares();
                mSmbHost = host;
                mSmbPath = "";
                runOnUiThread(() -> {
                    mAddHostBtn.setVisibility(View.GONE);
                    saveBrowseState();
                    showEntries(shares, L.shareCount(host, shares.size()));
                    mPathView.setText("smb://" + host);
                });
            } catch (Exception e) {
                android.util.Log.e("OsvSmb", "connect failed", e);
                runOnUiThread(() -> {
                    mStatus.setText(L.connectFailed(e.getMessage()));
                    Toast.makeText(this, L.toastConnectFailed(), Toast.LENGTH_LONG).show();
                    // Allow re-entering credentials (previous save is kept until overwritten)
                    promptCredentials(host, () -> connectAndShowShares(host));
                });
            }
        });
    }

    private void reload() {
        if (mMode == MODE_ABOUT) {
            showAboutGuide();
        } else if (mMode == MODE_SETTINGS) {
            showSettings();
        } else if (mMode == MODE_FAV) {
            loadFavorites();
        } else if (mMode == MODE_SHORTS) {
            loadShorts();
        } else if (mMode == MODE_LOCAL) {
            loadLocal();
        } else {
            loadSmb();
        }
    }

    private void loadFavorites() {
        refreshSortButton();
        if (mFavSection == FAV_ROOT) {
            mPathView.setText(L.favRoot());
            List<BrowserEntry> folders = new ArrayList<>();
            folders.add(new BrowserEntry(BrowserEntry.Kind.DIR, L.favVideos(), FAV_PATH_VIDEOS,
                    0, System.currentTimeMillis(), false));
            folders.add(new BrowserEntry(BrowserEntry.Kind.DIR, L.favPhotos(), FAV_PATH_PHOTOS,
                    0, System.currentTimeMillis() - 1, false));
            showEntries(folders, L.favRootStatus());
            return;
        }
        final boolean wantVideo = mFavSection == FAV_VIDEOS;
        mPathView.setText(wantVideo ? L.favPathVideos() : L.favPathPhotos());
        mStatus.setText(L.loadingFav());
        mIo.execute(() -> {
            // Thumbs / open need an SMB session; reconnect before listing when possible.
            try {
                ensureSmbConnected(preferredHostForFavorites());
            } catch (Exception e) {
                android.util.Log.w("OsvSmb", "fav smb prefetch: " + e.getMessage());
            }
            List<BrowserEntry> entries = listFavoriteEntries(wantVideo);
            runOnUiThread(() -> showEntries(entries, L.favCount(wantVideo, entries.size())));
        });
    }

    /** Background reconnect when opening the Favorites tab (no UI block). */
    private void prefetchSmbForFavorites() {
        mIo.execute(() -> {
            try {
                ensureSmbConnected(preferredHostForFavorites());
            } catch (Exception e) {
                android.util.Log.w("OsvSmb", "fav tab smb: " + e.getMessage());
            }
        });
    }

    /** Best-effort host for favorite SMB items (stored smbHost → last/browse → remembered). */
    private String preferredHostForFavorites() {
        for (VideoPrefs.FavItem item : VideoPrefs.listFavorites(this)) {
            if (item.smb && item.smbHost != null && !item.smbHost.isEmpty()) {
                return item.smbHost;
            }
        }
        SharedPreferences sp = getPrefs();
        String last = sp.getString("smb_last_host", "");
        if (last != null && !last.trim().isEmpty()) return last.trim();
        String browse = sp.getString("browse_smb_host", "");
        if (browse != null && !browse.trim().isEmpty()) return browse.trim();
        if (mSmbHost != null && !mSmbHost.isEmpty()) return mSmbHost;
        List<String> remembered = SmbDiscovery.rememberedHosts(sp);
        return remembered.isEmpty() ? null : remembered.get(0);
    }

    /**
     * Bind Wi‑Fi and ensure {@link SmbRepository} is logged in.
     * Favorites store {@code share/path} only; without this, cold-start play hits「未连接 SMB」.
     */
    private void ensureSmbConnected(String preferredHost) throws IOException {
        SmbNetwork.bindProcessToWifi(this);
        SmbRepository repo = SmbRepository.get();
        SharedPreferences sp = getPrefs();
        if (repo.isConnected()) {
            String cur = repo.getHost();
            if (preferredHost == null || preferredHost.isEmpty()
                    || preferredHost.equalsIgnoreCase(cur)) {
                return;
            }
        }
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        if (preferredHost != null && !preferredHost.trim().isEmpty()) {
            candidates.add(preferredHost.trim());
        }
        if (mSmbHost != null && !mSmbHost.isEmpty()) candidates.add(mSmbHost);
        String last = sp.getString("smb_last_host", "");
        if (last != null && !last.trim().isEmpty()) candidates.add(last.trim());
        String browse = sp.getString("browse_smb_host", "");
        if (browse != null && !browse.trim().isEmpty()) candidates.add(browse.trim());
        candidates.addAll(SmbDiscovery.rememberedHosts(sp));

        IOException lastErr = null;
        for (String host : candidates) {
            if (!SmbCredentials.has(sp, host)) continue;
            try {
                if (repo.isConnected() && host.equalsIgnoreCase(repo.getHost())) {
                    return;
                }
                android.util.Log.i("OsvSmb", "ensureSmbConnected → " + host);
                repo.connect(host,
                        SmbCredentials.user(sp, host),
                        SmbCredentials.pass(sp, host), "");
                SmbCredentials.markUsed(sp, host);
                return;
            } catch (IOException e) {
                lastErr = e;
                android.util.Log.w("OsvSmb", "ensure connect " + host + ": " + e.getMessage());
            }
        }
        if (lastErr != null) throw lastErr;
        throw new IOException("未连接 SMB（无已保存的主机凭据）");
    }

    private List<BrowserEntry> listFavoriteEntries(boolean videos) {
        List<BrowserEntry> out = new ArrayList<>();
        for (VideoPrefs.FavItem item : VideoPrefs.listFavorites(this)) {
            if (videos) {
                if (!item.isVideo()) continue;
            } else {
                if (!item.isPhoto()) continue;
            }
            if (!item.smb) {
                File f = new File(item.path);
                if (!f.isFile()) continue;
            }
            BrowserEntry.Kind kind;
            String lower = item.path.toLowerCase(Locale.US);
            if (lower.endsWith(".mp4")) kind = BrowserEntry.Kind.MP4;
            else if (BrowserEntry.isStillImageName(item.path)) kind = BrowserEntry.Kind.JPG;
            else kind = BrowserEntry.Kind.OSV;
            String name = item.path;
            int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            if (slash >= 0 && slash < name.length() - 1) name = name.substring(slash + 1);
            // Keep item.size so prefsKey matches the stored favorite key.
            long mtime = 0;
            long ctime = 0;
            long atime = 0;
            if (!item.smb) {
                LocalMeta meta = metaOf(new File(item.path));
                mtime = meta.mtime;
                ctime = meta.ctime;
                atime = meta.atime;
            }
            out.add(new BrowserEntry(kind, name, item.path, item.size, mtime, ctime, atime, item.smb));
        }
        return out;
    }

    private static boolean isFavVirtualDir(BrowserEntry e) {
        return e != null && e.kind == BrowserEntry.Kind.DIR
                && (FAV_PATH_VIDEOS.equals(e.path) || FAV_PATH_PHOTOS.equals(e.path));
    }

    // ------------------------------------------------------------- shorts page

    /** Background reconnect for the Shorts tab so cover extraction can use SMB. */
    private void prefetchSmbForShorts() {
        mIo.execute(() -> {
            try {
                String host = preferredHostForShorts();
                if (host != null && !host.trim().isEmpty()) ensureSmbConnected(host);
            } catch (Exception e) {
                android.util.Log.w("OsvShorts", "prefetch smb: " + e.getMessage());
            }
        });
    }

    private String preferredHostForShorts() {
        for (ShortsStore.Group g : ShortsStore.listAll(this)) {
            if (g.smb && g.host != null && !g.host.isEmpty()) return g.host;
        }
        return preferredHostForFavorites();
    }

    private void loadShorts() {
        refreshSortButton();
        mPathView.setText(L.shortsTitle());
        mStatus.setText(L.loadingShorts());
        mIo.execute(() -> {
            List<ShortsStore.Group> groups;
            try {
                groups = ShortsStore.listAll(this);
            } catch (Exception e) {
                android.util.Log.w("OsvShorts", "list failed: " + e.getMessage());
                groups = new ArrayList<>();
            }
            android.util.Log.i("OsvShorts", "loaded " + groups.size() + " group(s)");
            final List<ShortsStore.Group> out = groups;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (mMode == MODE_SHORTS) showShorts(out);
            });
        });
    }

    /**
     * Grid of clip cells; each cell's cover is the clip's opening frame.
     * <p>
     * Cell geometry/typography mirrors {@link #makeGridCell} so the Shorts page reads
     * exactly like the local video grid (square rounded thumb, name + meta below,
     * ⋮ overlay on the thumb).
     */
    private void showShorts(List<ShortsStore.Group> groups) {
        mVisibleEntries.clear();
        mSelectedPaths.clear();
        mSelecting = false;
        updateManageButtons();
        mFileList.removeAllViews();
        mShortsClips.clear();

        int total = 0;
        if (groups != null) {
            for (ShortsStore.Group g : groups) total += g.shorts.size();
        }
        mStatus.setText(L.shortsCount(total));
        android.util.Log.i("OsvShorts", "shorts page: " + total + " clip(s)");
        if (total == 0) {
            TextView empty = new TextView(this);
            empty.setText(L.emptyShorts());
            empty.setTextColor(0xFF9AA0A6);
            empty.setTextSize(15);
            empty.setLineSpacing(dp(3), 1.15f);
            mFileList.addView(empty);
            return;
        }

        final int gap = dp(10);
        final int usable = browseContentWidth();
        final int icon = gridIconSize();
        final int cols = gridColumnCount(usable, icon, gap);
        final int cellW = Math.max(dp(72), (usable - gap * (cols - 1)) / cols);
        final int thumbPx = Math.max(dp(56), Math.min(icon, cellW - dp(12)));

        LinearLayout row = null;
        int i = 0;
        for (ShortsStore.Group g : groups) {
            for (ShortsStore.Short s : g.shorts) {
                final VrActivity.ShortClip clip = new VrActivity.ShortClip(
                        g.uid, entryForGroup(g), s.startUs, s.endUs, g.host);
                mShortsClips.add(clip);
                if (i % cols == 0) {
                    row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rowLp.bottomMargin = gap;
                    row.setLayoutParams(rowLp);
                    mFileList.addView(row);
                }
                View card = makeShortCard(clip, cellW, thumbPx);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        cellW, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i % cols < cols - 1) lp.rightMargin = gap;
                card.setLayoutParams(lp);
                row.addView(card);
                i++;
            }
        }
    }

    /** Clip cell, laid out exactly like a local video cell in {@link #makeGridCell}. */
    private View makeShortCard(final VrActivity.ShortClip clip, int cellW, int iconPx) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(6), dp(6), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1E1E28);
        bg.setCornerRadius(dp(12));
        cell.setBackground(bg);

        FrameLayout thumbWrap = new FrameLayout(this);
        thumbWrap.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
        GradientDrawable plate = new GradientDrawable();
        plate.setColor(0xFF2A2A36);
        plate.setCornerRadius(dp(10));
        thumbWrap.setBackground(plate);
        clipRound(thumbWrap, dp(10));

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        thumbWrap.addView(iv);
        bindShortCover(iv, clip);
        addShortOverflowMenuButton(thumbWrap, clip);
        cell.addView(thumbWrap);

        TextView name = new TextView(this);
        name.setText(clip.entry.name != null && !clip.entry.name.isEmpty()
                ? clip.entry.name : clip.entry.path);
        name.setTextColor(Color.WHITE);
        name.setTextSize(14);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        name.setPadding(0, dp(8), 0, 0);
        cell.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView meta = new TextView(this);
        meta.setTextSize(12);
        meta.setGravity(Gravity.CENTER_HORIZONTAL);
        meta.setPadding(0, dp(2), 0, 0);
        if (!shortSourceExists(clip)) {
            meta.setText(L.shortMissing());
            meta.setTextColor(0xFFFF8A80);
        } else {
            String range = ShortsStore.formatRange(clip.startUs, clip.endUs);
            meta.setText(range + " · " + (clip.entry.smb ? "SMB" : L.localLabel()));
            meta.setTextColor(0xFF9AA0A6);
        }
        cell.addView(meta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cell.setOnClickListener(v -> playShort(clip));
        return cell;
    }

    /** The clip's source file is still reachable (SMB paths are kept optimistically). */
    private static boolean shortSourceExists(VrActivity.ShortClip clip) {
        if (clip == null || clip.entry == null) return false;
        if (clip.entry.path == null || clip.entry.path.isEmpty()) return false;
        return clip.entry.smb || new File(clip.entry.path).isFile();
    }

    private void bindShortCover(ImageView view, VrActivity.ShortClip clip) {
        final String tag = clip.uid + "@" + clip.startUs;
        view.setTag(tag);
        view.setImageBitmap(null);
        mIo.execute(() -> {
            // Disk cache first; extract the clip's opening frame only when missing.
            Bitmap b = mThumbs.loadCover(clip.uid, clip.startUs);
            if (b == null && shortSourceExists(clip)) {
                final BrowserEntry entry = clip.entry;
                try {
                    if (entry.smb) {
                        if (clip.host != null && !clip.host.isEmpty()) ensureSmbConnected(clip.host);
                        b = SmbThumbFetcher.fetch(this, entry, mSmbCache, clip.startUs);
                    } else {
                        b = ThumbnailCache.extractVideoAtFile(entry.path, clip.startUs);
                    }
                    if (b != null) mThumbs.saveCover(clip.uid, clip.startUs, b);
                } catch (Exception e) {
                    android.util.Log.w("OsvShorts", "cover " + entry.name + ": " + e.getMessage());
                }
            }
            final Bitmap fb = b;
            if (fb != null) {
                runOnUiThread(() -> {
                    if (tag.equals(view.getTag())) view.setImageBitmap(fb);
                });
            }
        });
    }

    private static BrowserEntry entryForGroup(ShortsStore.Group g) {
        String lower = g.path == null ? "" : g.path.toLowerCase(Locale.US);
        BrowserEntry.Kind kind = lower.endsWith(".mp4")
                ? BrowserEntry.Kind.MP4 : BrowserEntry.Kind.OSV;
        return new BrowserEntry(kind, g.name, g.path, g.size, 0, g.smb);
    }

    /** Open the clip at its position in the current Shorts grid. */
    private void playShort(VrActivity.ShortClip clip) {
        if (clip == null) return;
        int idx = -1;
        for (int i = 0; i < mShortsClips.size(); i++) {
            VrActivity.ShortClip c = mShortsClips.get(i);
            if (c.uid.equals(clip.uid) && c.startUs == clip.startUs) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            // Grid was rebuilt after this cell was bound; play just this clip.
            List<VrActivity.ShortClip> one = new ArrayList<>();
            one.add(clip);
            playShortAt(one, 0);
            return;
        }
        playShortAt(mShortsClips, idx);
    }

    /**
     * Play {@code clips[index]} as a Shorts clip: start at its opening frame, pause at its
     * end, and install the clip queue so HUD prev/next walk the clips instead of the
     * folder that holds the source files.
     */
    private void playShortAt(List<VrActivity.ShortClip> clips, int index) {
        if (clips == null || index < 0 || index >= clips.size()) return;
        VrActivity.ShortClip clip = clips.get(index);
        if (clip == null || clip.entry == null) return;
        if (!shortSourceExists(clip)) {
            Toast.makeText(this, L.shortMissing(), Toast.LENGTH_LONG).show();
            return;
        }
        if (clip.entry.smb && clip.host != null && !clip.host.isEmpty()) {
            VideoPrefs.setSmbHost(this, clip.entry.prefsKey(), clip.host);
        }
        VrActivity.setShortsQueue(clips, index);
        if (!VrActivity.isShortPlayback()
                || VrActivity.shortsQueue.size() != clips.size()
                || VrActivity.shortsQueueIndex != index) {
            // Would make the next HUD prev/next fall back to the source file's folder.
            android.util.Log.w("OsvLauncher", "shorts queue not installed for "
                    + clip.entry.name + " idx=" + index + "/" + clips.size()
                    + " queue=" + VrActivity.shortsQueue.size()
                    + " at=" + VrActivity.shortsQueueIndex);
        }
        mStatus.setText(L.playing(clip.entry.name));
        playEntryInternal(clip.entry, clip.startUs, true);
    }

    /** ⋮ overlay on the clip thumb, identical to the local video grid cells. */
    private void addShortOverflowMenuButton(FrameLayout thumbWrap, VrActivity.ShortClip clip) {
        TextView more = new TextView(this);
        more.setText("⋮");
        more.setTextColor(0xE6FFFFFF);
        more.setTextSize(22);
        more.setGravity(Gravity.CENTER);
        more.setPadding(dp(8), dp(2), dp(6), dp(4));
        more.setBackground(null);
        more.setShadowLayer(3f, 0f, 1f, 0x99000000);
        FrameLayout.LayoutParams moreLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        moreLp.gravity = Gravity.TOP | Gravity.END;
        more.setLayoutParams(moreLp);
        more.setOnClickListener(v -> showShortOverflowMenu(v, clip));
        thumbWrap.addView(more);
    }

    private void showShortOverflowMenu(View anchor, VrActivity.ShortClip clip) {
        TextView item = new TextView(this);
        item.setText(L.delete());
        item.setTextColor(0xFFE8EAED);
        item.setTextSize(12);
        item.setGravity(Gravity.CENTER);
        item.setPadding(dp(18), dp(10), dp(18), dp(10));
        item.setMinWidth(dp(72));
        GradientDrawable panel = new GradientDrawable();
        panel.setColor(0xFF101018);
        panel.setCornerRadius(dp(8));
        panel.setStroke(dp(1), 0xFF2A2A36);
        item.setBackground(panel);

        final PopupWindow popup = new PopupWindow(item,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(6));
        item.setOnClickListener(v -> {
            popup.dismiss();
            confirmDeleteShort(clip);
        });
        popup.showAsDropDown(anchor, 0, dp(2), Gravity.END);
    }

    private void confirmDeleteShort(VrActivity.ShortClip clip) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(L.hudShortDeleteTitle())
                .setMessage(L.hudShortDeleteConfirm())
                .setPositiveButton(L.delete(), (d, w) -> {
                    boolean ok = ShortsStore.deleteShortFromGroup(this, clip.uid, clip.startUs);
                    Toast.makeText(this, ok ? L.shortDeleted() : L.shortMissing(),
                            Toast.LENGTH_SHORT).show();
                    loadShorts();
                })
                .setNegativeButton(L.cancel(), null)
                .show();
    }

    private void loadLocal() {
        refreshSortButton();
        if (mLocalRoot == null || !mLocalRoot.isDirectory()) {
            mLocalRoot = primaryStorage();
        }
        if (mLocalDir == null || !mLocalDir.exists() || !mLocalDir.isDirectory()
                || !pathUnder(mLocalDir, mLocalRoot)) {
            mLocalDir = mLocalRoot;
            saveBrowseState();
            mStatus.setText(L.lastDirUnavailable());
        }
        mPathView.setText(mLocalDir.getAbsolutePath());
        String st = mStatus.getText() != null ? mStatus.getText().toString() : "";
        if (!st.contains("不可用") && !st.toLowerCase(Locale.US).contains("unavailable")) {
            mStatus.setText(isPrimaryVolume() ? L.listingLocal() : L.listingExternal());
        }
        final File dir = mLocalDir;
        final String label = isPrimaryVolume() ? L.localLabel() : L.externalStorage();
        mIo.execute(() -> {
            List<BrowserEntry> entries = listLocal(dir);
            runOnUiThread(() -> showEntries(entries, L.localListStatus(label, entries.size())));
        });
    }

    private List<BrowserEntry> listLocal(File dir) {
        List<BrowserEntry> out = new ArrayList<>();
        File[] children = dir.listFiles();
        if (children == null) return out;
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(".")) continue;
            LocalMeta meta = metaOf(child);
            if (child.isDirectory()) {
                if (name.equals("Android") || name.equals("cache")) continue;
                out.add(new BrowserEntry(BrowserEntry.Kind.DIR, name, child.getAbsolutePath(),
                        0, meta.mtime, meta.ctime, meta.atime, false));
            } else if (name.toLowerCase(Locale.US).endsWith(".osv")) {
                out.add(new BrowserEntry(BrowserEntry.Kind.OSV, name, child.getAbsolutePath(),
                        meta.size, meta.mtime, meta.ctime, meta.atime, false));
            } else if (name.toLowerCase(Locale.US).endsWith(".mp4")) {
                out.add(new BrowserEntry(BrowserEntry.Kind.MP4, name, child.getAbsolutePath(),
                        meta.size, meta.mtime, meta.ctime, meta.atime, false));
            } else if (BrowserEntry.isStillImageName(name)) {
                out.add(new BrowserEntry(BrowserEntry.Kind.JPG, name, child.getAbsolutePath(),
                        meta.size, meta.mtime, meta.ctime, meta.atime, false));
            }
        }
        return out;
    }

    /** Size and timestamps for a local file or folder. */
    private static final class LocalMeta {
        final long size;
        final long mtime;
        final long ctime;
        final long atime;

        LocalMeta(long size, long mtime, long ctime, long atime) {
            this.size = size;
            this.mtime = mtime;
            this.ctime = ctime;
            this.atime = atime;
        }
    }

    /**
     * Birth time comes from the filesystem when it stores one (SMB always does;
     * local exFAT/ext4 may only report last-modified). Access time follows the mount.
     */
    private static LocalMeta metaOf(File child) {
        long size = child.isDirectory() ? 0L : child.length();
        long mtime = child.lastModified();
        long ctime = mtime;
        long atime = mtime;
        try {
            BasicFileAttributes a = Files.readAttributes(child.toPath(), BasicFileAttributes.class);
            long m = a.lastModifiedTime().toMillis();
            long c = a.creationTime().toMillis();
            long at = a.lastAccessTime().toMillis();
            if (m > 0) mtime = m;
            if (c > 0) ctime = c;
            if (at > 0) atime = at;
        } catch (Exception ignored) {
        }
        return new LocalMeta(size, mtime, ctime, atime);
    }

    private void loadSmb() {
        refreshSortButton();
        if (mSmbHost == null) {
            scanSmbHosts();
            return;
        }
        if (mSmbPath == null || mSmbPath.isEmpty()) {
            // Re-list shares for current host
            if (!SmbRepository.get().isConnected()
                    || !mSmbHost.equals(SmbRepository.get().getHost())) {
                openSmbHost(mSmbHost);
                return;
            }
            mPathView.setText("smb://" + mSmbHost);
            mStatus.setText(L.listingShares());
            mIo.execute(() -> {
                try {
                    List<BrowserEntry> shares = SmbRepository.get().listShares();
                    runOnUiThread(() -> showEntries(shares, L.shareCount(mSmbHost, shares.size())));
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (isSmbLinkError(e)) {
                            // Dropped browse socket, not a missing share. Stay on this host.
                            mStatus.setText(L.smbInterrupted());
                            android.util.Log.w("OsvSmb", "list shares link error: " + e.getMessage());
                            return;
                        }
                        mStatus.setText(L.listSharesFailed(e.getMessage()));
                        mFileList.removeAllViews();
                        // Host unreachable / gone → SMB root (scan list)
                        mSmbHost = null;
                        mSmbPath = "";
                        mAddHostBtn.setVisibility(View.VISIBLE);
                        saveBrowseState();
                        mStatus.setText(L.lastPlaceUnavailableHosts());
                        scanSmbHosts();
                    });
                }
            });
            return;
        }
        final String path = mSmbPath;
        mPathView.setText("smb://" + mSmbHost + "/" + path);
        mStatus.setText(L.listingSmb());
        mIo.execute(() -> {
            try {
                if (!SmbRepository.get().isConnected()) {
                    SharedPreferences sp = getPrefs();
                    SmbRepository.get().connect(mSmbHost,
                            SmbCredentials.user(sp, mSmbHost),
                            SmbCredentials.pass(sp, mSmbHost), "");
                }
                SmbRepository.Parsed p = SmbRepository.parse(path);
                List<BrowserEntry> entries = SmbRepository.get().list(p.share, p.relative);
                runOnUiThread(() -> showEntries(entries, L.smbListStatus(entries.size())));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    android.util.Log.w("OsvSmb", "list failed, fallback: " + e.getMessage());
                    if (isSmbLinkError(e)) {
                        // Reconnect already ran inside list/ensureSession. Do not
                        // wipe the folder and rescan the whole LAN.
                        mStatus.setText(L.smbInterruptedDetail(e.getMessage()));
                        return;
                    }
                    // Path missing → try host share list; if that also fails, root
                    if (mSmbPath != null && !mSmbPath.isEmpty()) {
                        mSmbPath = "";
                        saveBrowseState();
                        mStatus.setText(L.lastDirUnavailableShares());
                        reload();
                    } else {
                        mSmbHost = null;
                        mSmbPath = "";
                        mAddHostBtn.setVisibility(View.VISIBLE);
                        saveBrowseState();
                        mStatus.setText(L.lastPlaceUnavailableHosts());
                        scanSmbHosts();
                    }
                });
            }
        });
    }

    private void scanSmbHosts() {
        refreshSortButton();
        if (mScanning) {
            mStatus.setText(L.scanningLan());
            return;
        }
        mScanning = true;
        mPathView.setText(L.lan());
        mStatus.setText(L.scanningLanDetail());
        mFileList.removeAllViews();
        mAddHostBtn.setVisibility(View.VISIBLE);
        mIo.execute(() -> {
            SmbNetwork.bindProcessToWifi(this);
            List<String> hosts = SmbDiscovery.scan(this, (done, total, found) -> {
                if (found != null) {
                    runOnUiThread(() -> mStatus.setText(L.scanningFound(found, done, total)));
                } else if (done % 32 == 0) {
                    runOnUiThread(() -> mStatus.setText(L.scanningProgress(done, total)));
                }
            });
            // Remembered accounts stay on disk; only show hosts whose SMB port is up.
            Set<String> scanned = new LinkedHashSet<>(hosts);
            runOnUiThread(() -> mStatus.setText(L.confirmingSavedHosts()));
            List<String> rememberedOnline = SmbDiscovery.filterOnline(
                    this, SmbDiscovery.rememberedHosts(getPrefs()), scanned);
            for (int i = rememberedOnline.size() - 1; i >= 0; i--) {
                String h = rememberedOnline.get(i);
                if (!hosts.contains(h)) hosts.add(0, h);
            }
            String last = getPrefs().getString("smb_last_host", "");
            if (last != null && !last.isEmpty() && hosts.contains(last)) {
                hosts.remove(last);
                hosts.add(0, last);
            }
            List<BrowserEntry> entries = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (int i = 0; i < hosts.size(); i++) {
                String h = hosts.get(i);
                entries.add(new BrowserEntry(BrowserEntry.Kind.HOST, h, h, 0, now - i, true));
            }
            mScanning = false;
            runOnUiThread(() -> {
                if (entries.isEmpty()) {
                    String hint = L.noOnlineHostsHint();
                    mStatus.setText(hint);
                    mVisibleEntries.clear();
                    mSelectedPaths.clear();
                    mSelecting = false;
                    mFileList.removeAllViews();
                    TextView empty = new TextView(this);
                    empty.setText(hint);
                    empty.setTextColor(0xFF9AA0A6);
                    empty.setTextSize(14);
                    mFileList.addView(empty);
                    updateManageButtons();
                } else {
                    showEntries(entries, L.foundHosts(entries.size()));
                }
            });
        });
    }

    /** File listings remember a sort. Host scan and share list keep their own order. */
    private boolean sortAppliesHere() {
        if (mMode == MODE_LOCAL || mMode == MODE_FAV) return true;
        return mMode == MODE_SMB && mSmbHost != null && mSmbPath != null && !mSmbPath.isEmpty();
    }

    private SharedPreferences sortPrefs() {
        return getSharedPreferences("dir_sort", MODE_PRIVATE);
    }

    /** Stable key for the folder currently on screen. */
    private String sortLocationKey() {
        if (mMode == MODE_FAV) return "fav:" + mFavSection;
        if (mMode == MODE_SMB) {
            String host = mSmbHost == null ? "" : mSmbHost;
            String path = mSmbPath == null ? "" : mSmbPath;
            return "smb:" + host + "/" + path;
        }
        File dir = mLocalDir != null ? mLocalDir : mLocalRoot;
        return "local:" + (dir != null ? dir.getAbsolutePath() : "");
    }

    private String currentSortId() {
        String id = sortPrefs().getString(sortLocationKey(), SORT_DEFAULT);
        if (id == null) return SORT_DEFAULT;
        for (String choice : AppLang.SORT_IDS) {
            if (choice.equals(id)) return id;
        }
        return SORT_DEFAULT;
    }

    private String sortLabel(String id) {
        return L.sortLabel(id);
    }

    private String withSortStatus(String status) {
        String label = sortLabel(currentSortId());
        String base = stripSortLabel(status);
        if (base.isEmpty()) return label;
        return base + " · " + label;
    }

    private static String stripSortLabel(String status) {
        if (status == null) return "";
        for (String id : AppLang.SORT_IDS) {
            for (boolean zh : new boolean[]{true, false}) {
                String suffix = " · " + AppLang.sortLabelFor(id, zh);
                if (status.endsWith(suffix)) {
                    return status.substring(0, status.length() - suffix.length());
                }
            }
        }
        return status;
    }

    private void refreshSortButton() {
        if (mSortBtn == null) return;
        boolean on = sortAppliesHere();
        mSortBtn.setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on) return;
        boolean custom = !SORT_DEFAULT.equals(currentSortId());
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(custom ? 0xFF1A73E8 : 0xFF3C4043);
        bg.setCornerRadius(dp(8));
        mSortBtn.setBackground(bg);
    }

    private void showSortMenu(View anchor) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setColor(0xFF101018);
        panelBg.setCornerRadius(dp(8));
        panelBg.setStroke(dp(1), 0xFF2A2A36);
        panel.setBackground(panelBg);
        panel.setPadding(dp(4), dp(4), dp(4), dp(4));

        final PopupWindow popup = new PopupWindow(panel,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(6));

        String current = currentSortId();
        for (String id0 : AppLang.SORT_IDS) {
            final String id = id0;
            String label = L.sortLabel(id);
            boolean selected = id.equals(current);
            TextView row = new TextView(this);
            row.setText(selected ? ("✓  " + label) : label);
            row.setTextColor(Color.WHITE);
            row.setTextSize(13);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setMinWidth(dp(160));
            if (selected) {
                GradientDrawable rowBg = new GradientDrawable();
                rowBg.setColor(0xFF1A73E8);
                rowBg.setCornerRadius(dp(6));
                row.setBackground(rowBg);
            }
            row.setOnClickListener(v -> {
                popup.dismiss();
                if (!id.equals(currentSortId())) setDirSort(id);
            });
            panel.addView(row);
        }
        popup.showAsDropDown(anchor, 0, dp(2), Gravity.END);
    }

    private void setDirSort(String id) {
        sortPrefs().edit().putString(sortLocationKey(), id).apply();
        String status = mStatus.getText() != null ? mStatus.getText().toString() : "";
        showEntries(new ArrayList<>(mVisibleEntries), stripSortLabel(status));
    }

    /** Folders first, then the saved key. Equal keys fall back to name A→Z. */
    private void sortBrowserEntries(List<BrowserEntry> entries) {
        final String id = currentSortId();
        final int colon = id.indexOf(':');
        final String key = colon >= 0 ? id.substring(0, colon) : "ctime";
        final boolean desc = id.endsWith(":desc");
        Collections.sort(entries, (a, b) -> {
            int ga = a.isDir() ? 0 : 1;
            int gb = b.isDir() ? 0 : 1;
            if (ga != gb) return ga - gb;
            int c;
            switch (key) {
                case "name":
                    c = compareName(a.name, b.name);
                    break;
                case "atime":
                    c = Long.compare(a.atime, b.atime);
                    break;
                case "mtime":
                    c = Long.compare(a.mtime, b.mtime);
                    break;
                case "size":
                    c = Long.compare(a.size, b.size);
                    break;
                case "ctime":
                default:
                    c = Long.compare(a.ctime, b.ctime);
                    break;
            }
            if (c == 0) return compareName(a.name, b.name);
            return desc ? -c : c;
        });
    }

    private int compareName(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        return mNameCollator.compare(a, b);
    }

    private void showEntries(List<BrowserEntry> entries, String status) {
        refreshSortButton();
        if (entries == null) entries = new ArrayList<>();
        if (sortAppliesHere()) {
            sortBrowserEntries(entries);
            status = withSortStatus(status);
        }
        mVisibleEntries.clear();
        mVisibleEntries.addAll(entries);
        // Drop selections that are no longer listed
        if (!mSelectedPaths.isEmpty()) {
            Set<String> keep = new LinkedHashSet<>();
            for (BrowserEntry e : mVisibleEntries) {
                if (mSelectedPaths.contains(e.path)) keep.add(e.path);
            }
            mSelectedPaths.clear();
            mSelectedPaths.addAll(keep);
        }
        mStatus.setText(status);
        mFileList.removeAllViews();
        if (entries == null || entries.isEmpty()) {
            TextView empty = new TextView(this);
            if (mMode == MODE_FAV && mFavSection == FAV_VIDEOS) {
                empty.setText(L.emptyFavVideos());
            } else if (mMode == MODE_FAV && mFavSection == FAV_PHOTOS) {
                empty.setText(L.emptyFavPhotos());
            } else {
                empty.setText(L.emptyFolder());
            }
            empty.setTextColor(0xFF9AA0A6);
            empty.setTextSize(15);
            mFileList.addView(empty);
            updateManageButtons();
            return;
        }
        mLastOsvPlaylist.clear();
        mLastPhotoPlaylist.clear();
        for (BrowserEntry e : entries) {
            if (e.isVideo()) mLastOsvPlaylist.add(e);
            else if (e.isPhoto()) mLastPhotoPlaylist.add(e);
        }

        final int gap = dp(10);
        final int usable = browseContentWidth();
        final int icon = gridIconSize();
        final int cols = gridColumnCount(usable, icon, gap);
        final int cellW = Math.max(dp(72), (usable - gap * (cols - 1)) / cols);
        final int thumbPx = Math.max(dp(56), Math.min(icon, cellW - dp(12)));

        LinearLayout row = null;
        for (int i = 0; i < entries.size(); i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.bottomMargin = gap;
                row.setLayoutParams(rowLp);
                mFileList.addView(row);
            }
            BrowserEntry e = entries.get(i);
            View cell = makeGridCell(e, cellW, thumbPx);
            LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i % cols < cols - 1) cellLp.rightMargin = gap;
            cell.setLayoutParams(cellLp);
            row.addView(cell);
            if (!e.isDir() && !e.smb) mThumbs.prefetchLocal(e);
        }
        updateManageButtons();
    }

    private int gridIconSize() {
        float wDp = browseContentWidth() / getResources().getDisplayMetrics().density;
        if (wDp >= 900) return dp(156);
        if (wDp >= 640) return dp(136);
        return dp(112);
    }

    private int gridColumnCount(int usablePx, int iconPx, int gapPx) {
        int cols = Math.max(2, usablePx / (iconPx + gapPx));
        return Math.min(cols, 5);
    }

    /** Clip view content (bitmaps) to a rounded rect. */
    private void clipRound(View view, float radiusPx) {
        final float r = Math.max(0f, radiusPx);
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r);
            }
        });
        view.setClipToOutline(true);
    }

    /** 2×2 of already-cached video/photo thumbs. Empty slots stay blank. */
    private View makeFolderMosaic(BrowserEntry entry, int iconPx) {
        int gap = dp(2);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
        GradientDrawable plate = new GradientDrawable();
        plate.setColor(0xFF3C4043);
        plate.setCornerRadius(dp(10));
        wrap.setBackground(plate);
        clipRound(wrap, dp(10));

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        ImageView[] slots = new ImageView[4];
        for (int row = 0; row < 2; row++) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 2; col++) {
                ImageView iv = new ImageView(this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackgroundColor(0xFF2A2A36);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (col == 0) lp.rightMargin = gap;
                line.addView(iv, lp);
                slots[row * 2 + col] = iv;
            }
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            if (row == 0) rowLp.bottomMargin = gap;
            grid.addView(line, rowLp);
        }
        wrap.addView(grid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView label = new TextView(this);
        label.setText("DIR");
        label.setTextColor(0xFFB0B8C8);
        label.setTextSize(22);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setGravity(Gravity.CENTER);
        wrap.addView(label, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final String tag = entry.path;
        wrap.setTag(tag);
        mIo.execute(() -> {
            List<Bitmap> pics = cachedFolderThumbs(entry);
            runOnUiThread(() -> {
                if (!tag.equals(wrap.getTag())) return;
                for (int i = 0; i < slots.length && i < pics.size(); i++) {
                    slots[i].setImageBitmap(pics.get(i));
                }
                if (!pics.isEmpty()) label.setVisibility(View.GONE);
            });
        });
        return wrap;
    }

    private List<Bitmap> cachedFolderThumbs(BrowserEntry dir) {
        List<Bitmap> out = new ArrayList<>();
        if (dir == null || dir.kind != BrowserEntry.Kind.DIR) return out;
        List<BrowserEntry> children;
        try {
            if (dir.smb) {
                if (!SmbRepository.get().isConnected()) return out;
                SmbRepository.Parsed p = SmbRepository.parse(dir.path);
                children = SmbRepository.get().list(p.share, p.relative);
            } else {
                children = listLocal(new File(dir.path));
            }
        } catch (Exception e) {
            return out;
        }
        List<BrowserEntry> media = new ArrayList<>();
        for (BrowserEntry e : children) {
            if (e.isVideo() || e.isPhoto()) media.add(e);
        }
        Collections.shuffle(media);
        for (BrowserEntry e : media) {
            if (out.size() >= 4) break;
            Bitmap b = mThumbs.loadCached(e);
            if (b != null) out.add(b);
        }
        return out;
    }

    private View makeGridCell(BrowserEntry entry, int cellW, int iconPx) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(6), dp(6), dp(6));
        boolean selected = mSelecting && canDeleteEntry(entry) && mSelectedPaths.contains(entry.path);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(selected ? 0xFF243447 : 0xFF1E1E28);
        bg.setCornerRadius(dp(12));
        if (selected) {
            bg.setStroke(dp(2), 0xFF8AB4F8);
        }
        cell.setBackground(bg);

        ImageView thumb = new ImageView(this);
        // Fisheye center-crop thumbs fill the square cell better with CENTER_CROP.
        thumb.setScaleType(entry.isDir() ? ImageView.ScaleType.CENTER_INSIDE : ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams tip = new LinearLayout.LayoutParams(iconPx, iconPx);
        tip.gravity = Gravity.CENTER_HORIZONTAL;
        thumb.setLayoutParams(tip);
        GradientDrawable ph = new GradientDrawable();
        ph.setColor(entry.isDir() ? 0xFF3C4043 : 0xFF2A2A36);
        ph.setCornerRadius(dp(10));
        thumb.setBackground(ph);
        if (entry.kind == BrowserEntry.Kind.HOST) {
            TextView hostIcon = new TextView(this);
            hostIcon.setText("PC");
            hostIcon.setTextColor(0xFF8AB4F8);
            hostIcon.setTextSize(28);
            hostIcon.setTypeface(Typeface.DEFAULT_BOLD);
            hostIcon.setGravity(Gravity.CENTER);
            hostIcon.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
            hostIcon.setBackground(ph);
            cell.addView(hostIcon);
        } else if (entry.kind == BrowserEntry.Kind.SHARE) {
            TextView shareIcon = new TextView(this);
            shareIcon.setText(L.share());
            shareIcon.setTextColor(0xFF81C995);
            shareIcon.setTextSize(22);
            shareIcon.setTypeface(Typeface.DEFAULT_BOLD);
            shareIcon.setGravity(Gravity.CENTER);
            shareIcon.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
            shareIcon.setBackground(ph);
            cell.addView(shareIcon);
        } else if (isFavVirtualDir(entry)) {
            TextView favFolder = new TextView(this);
            favFolder.setText(entry.name);
            favFolder.setTextColor(0xFFFF8A80);
            favFolder.setTextSize(22);
            favFolder.setTypeface(Typeface.DEFAULT_BOLD);
            favFolder.setGravity(Gravity.CENTER);
            favFolder.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
            favFolder.setBackground(ph);
            cell.addView(favFolder);
        } else if (entry.isDir()) {
            FrameLayout thumbWrap = new FrameLayout(this);
            thumbWrap.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
            View mosaic = makeFolderMosaic(entry, iconPx);
            mosaic.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            thumbWrap.addView(mosaic);
            if (!mSelecting) {
                addOverflowMenuButton(thumbWrap, entry);
            }
            cell.addView(thumbWrap);
        } else {
            FrameLayout thumbWrap = new FrameLayout(this);
            thumbWrap.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
            GradientDrawable thumbPlate = new GradientDrawable();
            thumbPlate.setColor(0xFF2A2A36);
            thumbPlate.setCornerRadius(dp(10));
            thumbWrap.setBackground(thumbPlate);
            clipRound(thumbWrap, dp(10));
            FrameLayout.LayoutParams tipFull = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            thumb.setLayoutParams(tipFull);
            thumb.setBackground(null);
            thumbWrap.addView(thumb);
            if (entry.smb) {
                mThumbs.bindSmb(thumb, entry, mSmbCache);
            } else {
                mThumbs.bind(thumb, entry, null);
            }
            String prefsKey = entry.prefsKey();
            if (VideoPrefs.isPlayed(this, prefsKey)) {
                addWatchedProgressBar(thumbWrap, iconPx,
                        VideoPrefs.progressFraction(this, prefsKey));
            }
            // Heart (top-left) + overflow ⋮ (top-right); hidden while multi-selecting.
            if (!mSelecting) {
                addFavoriteHeart(thumbWrap, entry, prefsKey);
                addOverflowMenuButton(thumbWrap, entry);
            }
            cell.addView(thumbWrap);
        }

        TextView name = new TextView(this);
        name.setText(entry.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(14);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        name.setPadding(0, dp(8), 0, 0);
        cell.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView meta = new TextView(this);
        if (entry.kind == BrowserEntry.Kind.HOST) {
            meta.setText(SmbCredentials.has(getPrefs(), entry.name) ? L.savedAccount() : L.tapToConnect());
        } else if (entry.kind == BrowserEntry.Kind.SHARE) {
            meta.setText(L.sharedFolder());
        } else if (isFavVirtualDir(entry)) {
            meta.setText(L.favoritesFolder());
        } else if (entry.isDir()) {
            meta.setText(L.folder());
        } else {
            final String prefsKey = entry.prefsKey();
            meta.setTag(prefsKey);
            final String sizeStr = String.format(Locale.CHINA, "%.1f MB", entry.size / (1024f * 1024f));
            final float frac = VideoPrefs.progressFraction(this, prefsKey);
            final boolean showPct = frac >= 0.f && VideoPrefs.isPlayed(this, prefsKey);
            long durUs = entry.isVideo() ? DurationCache.get(this, entry) : 0L;
            meta.setText(formatBrowseMeta(sizeStr, durUs, showPct, frac));
            if (entry.isVideo() && durUs <= 0L) {
                boolean thumbCached = mThumbs != null && mThumbs.hasCached(entry);
                DurationCache.request(this, entry, mSmbCache, thumbCached, us -> {
                    if (!prefsKey.equals(meta.getTag())) return;
                    meta.setText(formatBrowseMeta(sizeStr, us, showPct, frac));
                });
            }
        }
        meta.setTextColor(0xFF9AA0A6);
        meta.setTextSize(12);
        meta.setGravity(Gravity.CENTER_HORIZONTAL);
        meta.setPadding(0, dp(2), 0, 0);
        cell.addView(meta);

        if (mSelecting && canDeleteEntry(entry)) {
            TextView check = new TextView(this);
            boolean on = mSelectedPaths.contains(entry.path);
            check.setText(on ? "✓" : "○");
            check.setTextColor(on ? 0xFF8AB4F8 : 0xCCFFFFFF);
            check.setTextSize(18);
            check.setGravity(Gravity.CENTER);
            check.setPadding(dp(4), dp(2), dp(4), dp(2));
            GradientDrawable checkBg = new GradientDrawable();
            checkBg.setColor(0x99000000);
            checkBg.setCornerRadius(dp(10));
            check.setBackground(checkBg);
            // Overlay on first child when possible; otherwise append under meta.
            if (cell.getChildCount() > 0 && cell.getChildAt(0) instanceof FrameLayout) {
                FrameLayout wrap = (FrameLayout) cell.getChildAt(0);
                FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.gravity = Gravity.TOP | Gravity.START;
                clp.setMargins(dp(4), dp(4), 0, 0);
                wrap.addView(check, clp);
            } else if (cell.getChildCount() > 0) {
                View first = cell.getChildAt(0);
                cell.removeViewAt(0);
                FrameLayout wrap = new FrameLayout(this);
                wrap.setLayoutParams(new LinearLayout.LayoutParams(iconPx, iconPx));
                wrap.addView(first, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.gravity = Gravity.TOP | Gravity.START;
                clp.setMargins(dp(4), dp(4), 0, 0);
                wrap.addView(check, clp);
                cell.addView(wrap, 0);
            }
        }

        cell.setOnClickListener(v -> {
            if (mSelecting) {
                if (canDeleteEntry(entry)) toggleSelection(entry);
                return;
            }
            if (entry.kind == BrowserEntry.Kind.HOST) {
                openSmbHost(entry.path);
            } else if (entry.kind == BrowserEntry.Kind.SHARE) {
                mSmbPath = entry.path;
                saveBrowseState();
                reload();
            } else if (isFavVirtualDir(entry)) {
                exitSelectMode(false);
                mFavSection = FAV_PATH_VIDEOS.equals(entry.path) ? FAV_VIDEOS : FAV_PHOTOS;
                saveBrowseState();
                reload();
            } else if (entry.isDir()) {
                exitSelectMode(false);
                if (entry.smb) {
                    mSmbPath = entry.path;
                } else {
                    mLocalDir = new File(entry.path);
                }
                saveBrowseState();
                reload();
            } else {
                playEntry(entry);
            }
        });
        return cell;
    }

    /**
     * Watched-progress strip along the bottom of a media thumb.
     * <p>
     * Every played video gets one, including fully watched clips (full bar). The
     * fraction comes from the persisted high-water position, so looping back to 0
     * never collapses the bar and a finished video can't look unwatched.
     */
    private void addWatchedProgressBar(FrameLayout thumbWrap, int iconPx, float frac) {
        final int inset = dp(6);
        final int barH = dp(4);

        View track = new View(this);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(0x66000000);
        trackBg.setCornerRadius(dp(2));
        track.setBackground(trackBg);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barH);
        tp.gravity = Gravity.BOTTOM;
        tp.setMargins(inset, 0, inset, inset);
        thumbWrap.addView(track, tp);

        // Same inner width as the track; keep a sliver so "played, ~0%" still shows.
        final int innerW = Math.max(dp(4), iconPx - inset * 2);
        final float shown = frac < 0.f ? 0.f : Math.min(1.f, frac);
        final int fillW = Math.max(dp(4), Math.min(innerW, Math.round(innerW * shown)));
        View fill = new View(this);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setColor(0xFF8AB4F8);
        fillBg.setCornerRadius(dp(2));
        fill.setBackground(fillBg);
        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(fillW, barH);
        fp.gravity = Gravity.BOTTOM | Gravity.START;
        fp.setMargins(inset, 0, inset, inset);
        thumbWrap.addView(fill, fp);
    }

    /** Size · duration · optional watched % for browse cells. */
    private static String formatBrowseMeta(String sizeStr, long durationUs,
                                           boolean showPct, float frac) {
        String dur = DurationCache.formatUs(durationUs);
        StringBuilder sb = new StringBuilder(sizeStr);
        if (dur != null && !dur.isEmpty()) {
            sb.append(" · ").append(dur);
        }
        if (showPct) {
            sb.append(String.format(Locale.CHINA, " · %d%%", Math.round(frac * 100f)));
        }
        return sb.toString();
    }

    /** Outline / filled heart on media thumbs; same path size for both states. */
    private void addFavoriteHeart(FrameLayout thumbWrap, BrowserEntry entry, String prefsKey) {
        ImageView fav = new ImageView(this);
        int size = dp(22);
        boolean isFav = VideoPrefs.isFavorite(this, prefsKey);
        fav.setImageDrawable(heartDrawable(isFav));
        fav.setPadding(dp(4), dp(4), dp(4), dp(4));
        FrameLayout.LayoutParams favLp = new FrameLayout.LayoutParams(size + dp(8), size + dp(8));
        favLp.gravity = Gravity.TOP | Gravity.START;
        favLp.setMargins(dp(0), dp(0), 0, 0);
        fav.setLayoutParams(favLp);
        fav.setOnClickListener(v -> {
            String host = null;
            if (entry != null && entry.smb) {
                host = mSmbHost;
                if (host == null || host.isEmpty()) {
                    host = SmbRepository.get().getHost();
                }
            }
            boolean now = VideoPrefs.toggleFavorite(this, prefsKey, host);
            fav.setImageDrawable(heartDrawable(now));
            // Drop from favorites list immediately when unfavorited here.
            if (mMode == MODE_FAV && mFavSection != FAV_ROOT && !now) {
                reload();
            }
        });
        thumbWrap.addView(fav);
    }

    /** Same geometry for filled (red) and stroked (white) so sizes match. */
    private Drawable heartDrawable(boolean favorited) {
        final int color = favorited ? 0xFFE53935 : 0xE6FFFFFF;
        final boolean fill = favorited;
        final float stroke = dp(2);
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path path = new Path();

            @Override
            public void draw(Canvas canvas) {
                float w = getBounds().width();
                float h = getBounds().height();
                if (w <= 0 || h <= 0) return;
                float pad = stroke;
                float l = pad, t = pad, r = w - pad, b = h - pad;
                float cx = (l + r) * 0.5f;
                path.reset();
                // Identical heart outline for both states.
                path.moveTo(cx, b * 0.92f);
                path.cubicTo(l + (r - l) * 0.05f, t + (b - t) * 0.55f,
                        l - (r - l) * 0.05f, t + (b - t) * 0.08f,
                        cx, t + (b - t) * 0.28f);
                path.cubicTo(r + (r - l) * 0.05f, t + (b - t) * 0.08f,
                        r - (r - l) * 0.05f, t + (b - t) * 0.55f,
                        cx, b * 0.92f);
                path.close();
                paint.setColor(color);
                paint.setStrokeWidth(stroke);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeCap(Paint.Cap.ROUND);
                if (fill) {
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawPath(path, paint);
                } else {
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawPath(path, paint);
                }
            }

            @Override
            public void setAlpha(int alpha) {
                paint.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(ColorFilter colorFilter) {
                paint.setColorFilter(colorFilter);
            }

            @Override
            public int getOpacity() {
                return PixelFormat.TRANSLUCENT;
            }

            @Override
            public int getIntrinsicWidth() {
                return dp(22);
            }

            @Override
            public int getIntrinsicHeight() {
                return dp(22);
            }
        };
    }

    /** Vertical ⋮ on top-right; opens a menu with Delete. */
    private void addOverflowMenuButton(FrameLayout thumbWrap, BrowserEntry entry) {
        if (!canDeleteEntry(entry)) return;
        TextView more = new TextView(this);
        more.setText("⋮");
        more.setTextColor(0xE6FFFFFF);
        more.setTextSize(22);
        more.setGravity(Gravity.CENTER);
        more.setPadding(dp(8), dp(2), dp(6), dp(4));
        more.setBackground(null);
        more.setShadowLayer(3f, 0f, 1f, 0x99000000);
        FrameLayout.LayoutParams moreLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        moreLp.gravity = Gravity.TOP | Gravity.END;
        moreLp.setMargins(0, dp(0), dp(0), 0);
        more.setLayoutParams(moreLp);
        more.setOnClickListener(v -> showEntryOverflowMenu(v, entry));
        thumbWrap.addView(more);
    }

    /** Dark popup matching browser chrome (0xFF101018), not the system light menu. */
    private void showEntryOverflowMenu(View anchor, BrowserEntry entry) {
        TextView item = new TextView(this);
        item.setText(L.delete());
        item.setTextColor(0xFFE8EAED);
        item.setTextSize(12);
        item.setGravity(Gravity.CENTER);
        item.setPadding(dp(18), dp(10), dp(18), dp(10));
        item.setMinWidth(dp(72));

        GradientDrawable panel = new GradientDrawable();
        panel.setColor(0xFF101018);
        panel.setCornerRadius(dp(8));
        panel.setStroke(dp(1), 0xFF2A2A36);
        item.setBackground(panel);

        final PopupWindow popup = new PopupWindow(item,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(6));
        item.setOnClickListener(v -> {
            popup.dismiss();
            confirmDeleteOne(entry);
        });
        // Below the ⋮ anchor, aligned to its end edge.
        popup.showAsDropDown(anchor, 0, dp(2), Gravity.END);
    }

    /** Folders / media tiles can be deleted; hosts, shares, and virtual fav folders cannot. */
    private static boolean canDeleteEntry(BrowserEntry e) {
        if (e == null || isFavVirtualDir(e)) return false;
        return e.kind == BrowserEntry.Kind.DIR || e.isVideo() || e.isPhoto();
    }

    private boolean hasDeletableEntries() {
        for (BrowserEntry e : mVisibleEntries) {
            if (canDeleteEntry(e)) return true;
        }
        return false;
    }

    private void enterSelectMode() {
        if (!hasDeletableEntries()) {
            Toast.makeText(this, L.noDeletable(), Toast.LENGTH_SHORT).show();
            return;
        }
        mSelecting = true;
        mSelectedPaths.clear();
        updateManageButtons();
        showEntries(new ArrayList<>(mVisibleEntries), mStatus.getText() != null
                ? mStatus.getText().toString() : L.selectToDelete());
        mStatus.setText(L.tapThenDelete());
    }

    private void exitSelectMode(boolean refreshUi) {
        if (!mSelecting && mSelectedPaths.isEmpty()) {
            updateManageButtons();
            return;
        }
        mSelecting = false;
        mSelectedPaths.clear();
        updateManageButtons();
        if (refreshUi && !mVisibleEntries.isEmpty()) {
            String status = mStatus.getText() != null ? mStatus.getText().toString() : "";
            if (L.looksLikeSelectPrompt(status)) {
                status = L.itemCount(mVisibleEntries.size());
            }
            showEntries(new ArrayList<>(mVisibleEntries), status);
        }
    }

    private void updateManageButtons() {
        if (mSelectBtn == null || mDeleteBtn == null || mCancelSelectBtn == null) return;
        if (mMode == MODE_ABOUT || mMode == MODE_SETTINGS || mMode == MODE_SHORTS) {
            mSelectBtn.setVisibility(View.GONE);
            mDeleteBtn.setVisibility(View.GONE);
            mCancelSelectBtn.setVisibility(View.GONE);
            return;
        }
        boolean canManage = hasDeletableEntries();
        if (mSelecting) {
            mSelectBtn.setVisibility(View.GONE);
            mDeleteBtn.setVisibility(View.VISIBLE);
            mCancelSelectBtn.setVisibility(View.VISIBLE);
            int n = mSelectedPaths.size();
            mDeleteBtn.setText(L.deleteWithCount(n));
            mDeleteBtn.setEnabled(n > 0);
            mDeleteBtn.setAlpha(n > 0 ? 1f : 0.45f);
        } else {
            mSelectBtn.setVisibility(canManage ? View.VISIBLE : View.GONE);
            mDeleteBtn.setVisibility(View.GONE);
            mCancelSelectBtn.setVisibility(View.GONE);
        }
    }

    private void toggleSelection(BrowserEntry entry) {
        if (!canDeleteEntry(entry)) return;
        if (mSelectedPaths.contains(entry.path)) {
            mSelectedPaths.remove(entry.path);
        } else {
            mSelectedPaths.add(entry.path);
        }
        updateManageButtons();
        String base = L.selectedCount(mSelectedPaths.size());
        showEntries(new ArrayList<>(mVisibleEntries), base);
    }

    private void confirmDeleteOne(BrowserEntry entry) {
        if (!canDeleteEntry(entry)) return;
        String msg = entry.kind == BrowserEntry.Kind.DIR
                ? L.confirmDeleteFolder(entry.name)
                : L.confirmDeleteFile(entry.name);
        new android.app.AlertDialog.Builder(this)
                .setTitle(L.delete())
                .setMessage(msg)
                .setPositiveButton(L.delete(), (d, w) -> {
                    List<BrowserEntry> one = new ArrayList<>();
                    one.add(entry);
                    performDelete(one);
                })
                .setNegativeButton(L.cancel(), null)
                .show();
    }

    private void confirmDeleteSelected() {
        if (mSelectedPaths.isEmpty()) {
            Toast.makeText(this, L.selectFirst(), Toast.LENGTH_SHORT).show();
            return;
        }
        List<BrowserEntry> targets = selectedEntries();
        if (targets.isEmpty()) {
            Toast.makeText(this, L.selectFirst(), Toast.LENGTH_SHORT).show();
            return;
        }
        boolean hasDir = false;
        for (BrowserEntry e : targets) {
            if (e.kind == BrowserEntry.Kind.DIR) {
                hasDir = true;
                break;
            }
        }
        String msg = L.confirmDeleteMany(targets.size(), hasDir);
        new android.app.AlertDialog.Builder(this)
                .setTitle(L.batchDelete())
                .setMessage(msg)
                .setPositiveButton(L.delete(), (d, w) -> performDelete(targets))
                .setNegativeButton(L.cancel(), null)
                .show();
    }

    private List<BrowserEntry> selectedEntries() {
        List<BrowserEntry> out = new ArrayList<>();
        for (BrowserEntry e : mVisibleEntries) {
            if (mSelectedPaths.contains(e.path) && canDeleteEntry(e)) out.add(e);
        }
        return out;
    }

    private void performDelete(List<BrowserEntry> targets) {
        if (targets == null || targets.isEmpty()) return;
        mStatus.setText(L.deleting());
        final List<BrowserEntry> copy = new ArrayList<>(targets);
        mIo.execute(() -> {
            int ok = 0;
            int fail = 0;
            boolean accessDenied = false;
            boolean inUse = false;
            String lastErr = null;
            for (BrowserEntry e : copy) {
                try {
                    if (e.smb) {
                        SmbRepository.get().delete(e.path, e.kind == BrowserEntry.Kind.DIR);
                    } else {
                        if (!deleteLocalRecursive(new File(e.path))) {
                            throw new Exception(L.cannotDelete(e.name));
                        }
                    }
                    ok++;
                } catch (Exception ex) {
                    fail++;
                    if (e.smb && SmbRepository.isAccessDenied(ex)) {
                        accessDenied = true;
                        lastErr = L.smbNoWritePermission();
                    } else {
                        if (e.smb && SmbRepository.isSharingViolation(ex)) inUse = true;
                        lastErr = ex.getMessage();
                    }
                    android.util.Log.w("OsvLauncher", "delete failed: " + e.path, ex);
                }
            }
            final int okF = ok;
            final int failF = fail;
            final boolean deniedF = accessDenied;
            final boolean inUseF = inUse;
            final String errF = lastErr;
            runOnUiThread(() -> {
                mSelecting = false;
                mSelectedPaths.clear();
                updateManageButtons();
                if (failF == 0) {
                    Toast.makeText(this, L.deletedOk(okF), Toast.LENGTH_SHORT).show();
                } else if (deniedF) {
                    // Dialog is centered and fully readable; Toast sits low and truncates on Quest.
                    if (okF > 0) {
                        mStatus.setText(L.deleteDone(okF, failF, ""));
                    } else {
                        mStatus.setText(L.smbNoWritePermissionTitle());
                    }
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(L.smbNoWritePermissionTitle())
                            .setMessage(L.smbNoWritePermission())
                            .setPositiveButton(L.ok(), null)
                            .show();
                } else if (inUseF) {
                    mStatus.setText(okF > 0 ? L.deleteDone(okF, failF, "") : L.fileInUseTitle());
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(L.fileInUseTitle())
                            .setMessage(L.fileInUse())
                            .setPositiveButton(L.ok(), null)
                            .show();
                } else {
                    String extra = errF != null
                            ? (L.isZh() ? ("（" + errF + "）") : (" (" + errF + ")"))
                            : "";
                    Toast.makeText(this, L.deleteDone(okF, failF, extra), Toast.LENGTH_LONG).show();
                }
                reload();
            });
        });
    }

    private boolean deleteLocalRecursive(File f) {
        if (f == null || !f.exists()) return true;
        // Never delete a volume root (primary or USB).
        if (isKnownVolumeRoot(f)) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (!deleteLocalRecursive(k)) return false;
                }
            }
        }
        return f.delete();
    }

    private static boolean isJpegName(String name) {
        return BrowserEntry.isStillImageName(name);
    }

    private void playEntry(BrowserEntry entry) {
        playEntryInternal(entry, -1L, false);
    }

    /**
     * Shared body of playback. {@code fromShorts} keeps the clip queue that
     * {@link #playShortAt} installed, so the HUD prev/next buttons stay on Shorts clips
     * instead of the folder playlist; {@code startUs} (≥0) overrides the saved resume
     * point for a Shorts clip. The clip's end comes from that same queue
     * ({@link VrActivity#getPlaybackEndUs()}).
     */
    private void playEntryInternal(BrowserEntry entry, long startUs,
                                   boolean fromShorts) {
        VrActivity.pendingStartPositionUs = startUs;
        if (!fromShorts) VrActivity.setShortsQueue(null, -1);
        VrActivity.contentUri = "";
        VrActivity.photoMode = entry.isPhoto();
        final List<BrowserEntry> queueSource =
                entry.isPhoto() ? mLastPhotoPlaylist : mLastOsvPlaylist;
        // A queue handoff (HUD prev/next, delete → autoplay) can reach a re-created
        // Launcher before its async folder scan fills the playlist above. Rebuilding
        // from that empty list would wipe VrActivity.playQueue and disable the HUD
        // prev/next for the next session, so keep the queue this handoff walks.
        if (!queueSource.isEmpty() || !VrActivity.keepPlayQueueFor(entry)) {
            VrActivity.setPlayQueue(queueSource, entry);
        }
        VrActivity.videoKey = entry.prefsKey();
        // Stop gallery thumb SMB so the play stream keeps the link.
        if (mThumbs != null) mThumbs.pauseForPlayback();
        if (entry.isPhoto()) {
            if (entry.smb) {
                mStatus.setText(L.restoringSmb());
                mIo.execute(() -> {
                    try {
                        String host = smbHostForEntry(entry);
                        ensureSmbConnected(host);
                        if (host == null || host.isEmpty()) {
                            host = SmbRepository.get().getHost();
                        }
                        if (host != null && !host.isEmpty()) {
                            VideoPrefs.setSmbHost(this, entry.prefsKey(), host);
                        }
                        final String mode = resolveJpegMode(entry);
                        runOnUiThread(() -> {
                            VrActivity.videoMode = mode;
                            startVr(entry.name, -1);
                        });
                    } catch (Exception e) {
                        android.util.Log.e("OsvSmb", "fav photo smb failed", e);
                        runOnUiThread(() -> {
                            if (mThumbs != null) mThumbs.resumeAfterPlayback();
                            mStatus.setText(L.smbPlayFailed(e.getMessage()));
                            Toast.makeText(this, L.cannotPlay(e.getMessage()), Toast.LENGTH_LONG).show();
                        });
                    }
                });
                return;
            }
            VrActivity.videoMode = resolveJpegMode(entry);
            startVr(entry.name, -1);
            return;
        }
        if (!entry.smb) {
            VrActivity.videoMode = resolveMp4OrOsvMode(entry);
            playPath(entry.path);
            return;
        }
        // Fully cached → same as local (skipped while SmbPlayCache.ENABLED == false)
        if (SmbPlayCache.ENABLED && mSmbCache.isReady(entry)) {
            mStatus.setText(L.cacheHitPlaying());
            File cached = mSmbCache.resolve(entry);
            VrActivity.videoMode = entry.kind == BrowserEntry.Kind.MP4
                    ? Mp4Probe.detectMode(cached.getAbsolutePath())
                    : entry.videoMode();
            playPath(cached.getAbsolutePath());
            return;
        }
        mStatus.setText(L.openingSmbStream(!SmbPlayCache.ENABLED));
        mIo.execute(() -> {
            try {
                String host = smbHostForEntry(entry);
                ensureSmbConnected(host);
                if (host == null || host.isEmpty()) {
                    host = SmbRepository.get().getHost();
                }
                if (host != null && !host.isEmpty()) {
                    VideoPrefs.setSmbHost(this, entry.prefsKey(), host);
                }
                // Open stream first, then probe the play FD (MMR + moov) — same reliability
                // as local. Pre-open detectModeSmb can miss kfix when a large tail read
                // stalls and only returns the older half of the window.
                final int fd = SmbStreamingSession.start(this, entry, mSmbCache);
                String mode = entry.kind == BrowserEntry.Kind.OSV
                        ? "190-FISHEYE"
                        : Mp4Probe.detectModeFromPlayFd(fd);
                if (entry.kind == BrowserEntry.Kind.MP4
                        && (mode == null || Mp4Probe.MODE_2D.equals(mode))) {
                    String viaSmb = Mp4Probe.detectModeSmb(entry.path);
                    if (viaSmb != null && !Mp4Probe.MODE_2D.equals(viaSmb)) {
                        mode = viaSmb;
                    }
                } else if (entry.kind != BrowserEntry.Kind.MP4
                        && entry.kind != BrowserEntry.Kind.OSV) {
                    mode = entry.videoMode();
                }
                android.util.Log.i("OsvSmb", "play mode=" + mode + " path=" + entry.path);
                final String modeF = mode;
                runOnUiThread(() -> {
                    VrActivity.videoMode = modeF;
                    mStatus.setText(L.playing(entry.name));
                    playFd(entry.name, fd);
                });
            } catch (Exception e) {
                android.util.Log.e("OsvSmb", "stream play failed", e);
                SmbStreamingSession.releaseCurrent();
                runOnUiThread(() -> {
                    if (mThumbs != null) mThumbs.resumeAfterPlayback();
                    mStatus.setText(L.smbPlayFailed(e.getMessage()));
                    Toast.makeText(this, L.cannotPlay(e.getMessage()), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    /** Host remembered on the prefs key, else current / last SMB host. */
    private String smbHostForEntry(BrowserEntry entry) {
        if (entry == null || !entry.smb) return null;
        VideoPrefs.State s = VideoPrefs.load(this, entry.prefsKey());
        if (s != null && s.smbHost != null && !s.smbHost.isEmpty()) return s.smbHost;
        if (mSmbHost != null && !mSmbHost.isEmpty()) return mSmbHost;
        return preferredHostForFavorites();
    }

    /** MP4: TB fisheye / ≈2:1 SBS ERP / else flat 2D. */
    private static String resolveMp4OrOsvMode(BrowserEntry entry) {
        if (entry == null) return "190-FISHEYE";
        if (entry.kind == BrowserEntry.Kind.OSV) return "190-FISHEYE";
        if (entry.kind != BrowserEntry.Kind.MP4) return entry.videoMode();
        if (entry.smb) return Mp4Probe.detectModeSmb(entry.path);
        return Mp4Probe.detectMode(entry.path);
    }

    /** JPEG: ≈2:1 → SBS ERP VR180, else flat 2D. */
    private static String resolveJpegMode(BrowserEntry entry) {
        if (entry == null || entry.kind != BrowserEntry.Kind.JPG) return Mp4Probe.MODE_2D;
        if (entry.smb) return Mp4Probe.detectJpegModeSmb(entry.path);
        return Mp4Probe.detectJpegMode(entry.path);
    }

    private static void applyVideoMode(String nameOrPath) {
        String s = nameOrPath == null ? "" : nameOrPath.toLowerCase(Locale.US);
        if (s.endsWith(".mp4")) {
            File f = nameOrPath != null ? new File(nameOrPath) : null;
            if (f != null && f.isFile()) {
                VrActivity.videoMode = Mp4Probe.detectMode(f.getAbsolutePath());
            } else if (!Mp4Probe.isProbedMp4Mode(VrActivity.videoMode)) {
                // SMB playFd only has a display name — keep mode set by playEntry.
                VrActivity.videoMode = Mp4Probe.MODE_2D;
            }
        } else if (BrowserEntry.isStillImageName(s)) {
            File f = nameOrPath != null ? new File(nameOrPath) : null;
            if (f != null && f.isFile()) {
                VrActivity.videoMode = Mp4Probe.detectJpegMode(f.getAbsolutePath());
            } else if (!Mp4Probe.isProbedMp4Mode(VrActivity.videoMode)) {
                VrActivity.videoMode = Mp4Probe.MODE_2D;
            }
        } else {
            VrActivity.videoMode = "190-FISHEYE";
        }
    }

    private void playPath(String path) {
        VrActivity.contentUri = "";
        applyVideoMode(path);
        SmbStreamingSession.releaseCurrent();
        // Quest / scoped storage: prefer a read-only FD for MediaExtractor.
        try {
            File f = new File(path);
            if (f.isFile()) {
                if (VrActivity.videoKey == null || VrActivity.videoKey.isEmpty()) {
                    VrActivity.videoKey = VideoPrefs.keyForPath(path, f.length(), false);
                }
                ParcelFileDescriptor pfd =
                        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                startVr(path, pfd.detachFd());
                return;
            }
        } catch (Exception e) {
            android.util.Log.w("OsvLauncher", "open FD failed for " + path + ": " + e.getMessage());
        }
        if ((VrActivity.videoKey == null || VrActivity.videoKey.isEmpty()) && path != null) {
            File f = new File(path);
            VrActivity.videoKey = VideoPrefs.keyForPath(path, f.isFile() ? f.length() : 0L, false);
        }
        startVr(path, -1);
    }

    private void playFd(String displayName, int fd) {
        applyVideoMode(displayName);
        startVr(displayName != null ? displayName : "", fd);
    }

    private void playUri(Uri uri) {
        // External VIEW has no folder playlist and starts from the beginning.
        VrActivity.pendingStartPositionUs = -1L;
        VrActivity.playQueue.clear();
        VrActivity.playQueueIndex = -1;
        VrActivity.setShortsQueue(null, -1);
        String path = tryResolvePath(uri);
        if (path != null && new File(path).exists()) {
            File f = new File(path);
            VrActivity.photoMode = isJpegName(f.getName());
            VrActivity.videoKey = VideoPrefs.keyForPath(path, f.length(), false);
            playPath(path);
            return;
        }
        ParcelFileDescriptor pfd = null;
        try {
            pfd = getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) {
                Toast.makeText(this, L.cannotOpenFile(), Toast.LENGTH_LONG).show();
                return;
            }
            String name = queryDisplayName(uri);
            applyUriOpenMode(name, pfd);
            VrActivity.contentUri = uri.toString();
            VrActivity.videoKey = VideoPrefs.keyForPath("uri:" + uri, 0L, false);
            // Keep the mode already probed; playFd must not overwrite with name-only fallback.
            int fd = pfd.detachFd();
            pfd = null;
            android.util.Log.i("OsvLauncher", "playUri mode=" + VrActivity.videoMode + " name=" + name
                    + " uri=" + uri);
            startVr(name != null ? name : "", fd);
        } catch (Exception e) {
            Toast.makeText(this, L.openFailed(e.getMessage()), Toast.LENGTH_LONG).show();
        } finally {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * System file browser hands a content URI. Probe the FD so we do not keep
     * the default {@code 190-FISHEYE} and paint every clip as an OSV.
     */
    private static void applyUriOpenMode(String displayName, ParcelFileDescriptor pfd) {
        String s = displayName == null ? "" : displayName.toLowerCase(Locale.US);
        VrActivity.photoMode = BrowserEntry.isStillImageName(s);
        if (VrActivity.photoMode) {
            VrActivity.videoMode = Mp4Probe.detectJpegModeFd(pfd);
            return;
        }
        if (s.endsWith(".osv")) {
            VrActivity.videoMode = "190-FISHEYE";
            return;
        }
        // Most video/* / octet-stream opens are MP4-family (Q3U, SBS, flat).
        if (s.endsWith(".mp4") || s.endsWith(".mov") || s.endsWith(".m4v") || s.isEmpty()
                || !s.contains(".")) {
            VrActivity.videoMode = Mp4Probe.detectModeFd(pfd);
            return;
        }
        // Unknown extension: still probe ISO-BMFF; fall back to flat 2D, never OSV.
        String probed = Mp4Probe.detectModeFd(pfd);
        VrActivity.videoMode = Mp4Probe.isProbedMp4Mode(probed) ? probed : Mp4Probe.MODE_2D;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Exception ignored) {
        }
        return uri.toString();
    }

    private String tryResolvePath(Uri uri) {
        if (uri == null) return null;
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return uri.getPath();
        }
        String p = uri.getPath();
        if (p != null && p.startsWith("/storage/")) {
            return p;
        }
        try {
            String docId = android.provider.DocumentsContract.getDocumentId(uri);
            if (docId != null && docId.contains(":")) {
                String[] parts = docId.split(":", 2);
                if ("primary".equalsIgnoreCase(parts[0])) {
                    return Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + parts[1];
                }
                return "/storage/" + parts[0] + "/" + parts[1];
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void startVr(String path, int fd) {
        // Previous NativeActivity android_main may still be tearing down OpenXR —
        // starting a second VR session in the same process wedges playback.
        if (VrActivity.isNativeLoopRunning()) {
            mStatus.setText(L.endingPrevious());
            mIo.execute(() -> {
                boolean idle = VrActivity.awaitNativeLoopIdle(5000);
                runOnUiThread(() -> {
                    if (!idle) {
                        mStatus.setText(L.previousStillRunning());
                        Toast.makeText(this, L.toastTryLater(), Toast.LENGTH_SHORT).show();
                        if (fd >= 0) {
                            try {
                                ParcelFileDescriptor.adoptFd(fd).close();
                            } catch (Exception ignored) {
                            }
                            SmbStreamingSession.releaseCurrent();
                        }
                        return;
                    }
                    launchVrNow(path, fd);
                });
            });
            return;
        }
        launchVrNow(path, fd);
    }

    private void launchVrNow(String path, int fd) {
        VrActivity.videoPath = path != null ? path : "";
        VrActivity.videoFd = fd;
        Intent intent = new Intent(this, VrActivity.class);
        intent.putExtra(VrActivity.EXTRA_VIDEO_PATH, VrActivity.videoPath);
        startActivity(intent);
        // PICO OS 5 (Android 10) hides the 2D launcher automatically once the VR
        // session takes over the compositor — do NOT finish it there (see
        // hideBrowseWindowForVr). OS 6+ has no such handoff and needs the manual hide.
        hideBrowseWindowForVr();
    }

    /**
     * Remove the 2D browse window while a VR session owns the display, on OS 6+ only.
     *
     * On OS 6 (API 30+) the system keeps compositing the 2D window over the XR
     * frame, and even View.GONE leaves the Window's surface (and its last frame)
     * visible, so finishing the activity is the only way to hide it.
     *
     * On OS 5 / Android 10 (API 29, PICO 4) the system already drops the 2D layer.
     * Finishing here destroys the task's root/LAUNCHER activity: then
     * VrActivity.exitToLauncher()'s CLEAR_TOP|SINGLE_TOP can no longer bring the
     * root back, and the native loop's 1500ms force-finish (main.cpp) tears down
     * the now-empty task — pressing B quits the whole app instead of returning to
     * browse. Keeping the activity merely stopped in the task restores the
     * pre-OS6 behaviour, which worked correctly on PICO 4.
     */
    private void hideBrowseWindowForVr() {
        if (Build.VERSION.SDK_INT < 30) {
            android.util.Log.i("OsvLauncher", "OS5: keep browse window (system hides 2D layer)");
            return;
        }
        android.util.Log.i("OsvLauncher", "finish browse window for VR");
        // Keep the SMB playback session alive across this finish(): VrActivity has
        // already taken ownership via peekCurrent() and will release it on exit.
        mHandoffSmbToVr = true;
        finish();
    }

    /** Restore the 2D browse window when returning from VR. */
    private void showBrowseWindowAfterVr() {
        try {
            android.view.View decor = getWindow().getDecorView();
            if (decor != null && decor.getVisibility() != android.view.View.VISIBLE) {
                android.util.Log.i("OsvLauncher", "show browse window (VISIBLE)");
                decor.setVisibility(android.view.View.VISIBLE);
            }
        } catch (Throwable t) {
            android.util.Log.w("OsvLauncher", "show browse window: " + t);
        }
    }

    /**
     * After HUD prev/next: open the adjacent item. Shorts playback walks the clip queue
     * (same order as the Shorts grid); normal playback walks the current folder queue.
     */
    private boolean consumePendingAdjacentPlay() {
        int delta = VrActivity.pendingPlayDelta.getAndSet(0);
        if (delta == 0) return false;
        if (VrActivity.isShortPlayback()) {
            int idx = VrActivity.shortsQueueIndex + delta;
            if (idx < 0 || idx >= VrActivity.shortsQueue.size()) {
                android.util.Log.w("OsvLauncher", "adjacent short out of range idx=" + idx);
                return false;
            }
            List<VrActivity.ShortClip> clips = new ArrayList<>(VrActivity.shortsQueue);
            VrActivity.ShortClip clip = clips.get(idx);
            mStatus.setText(L.adjacentItem(delta > 0, clip.entry.name));
            playShortAt(clips, idx);
            return true;
        }
        int idx = VrActivity.playQueueIndex + delta;
        if (idx < 0 || idx >= VrActivity.playQueue.size()) {
            android.util.Log.w("OsvLauncher", "adjacent play out of range idx=" + idx);
            return false;
        }
        BrowserEntry next = VrActivity.playQueue.get(idx);
        mStatus.setText(L.adjacentItem(delta > 0, next.name));
        playEntry(next);
        return true;
    }

    /**
     * Shorts feed loop: native reached a clip's end and the next clip lives in another
     * file, so it exited VR after advancing {@link VrActivity#shortsQueueIndex}. Open
     * that clip, which may wrap around to the first one.
     */
    private boolean consumePendingShortLoopNext() {
        if (!VrActivity.pendingShortLoopNext.getAndSet(false)) return false;
        if (!VrActivity.isShortPlayback()) return false;
        List<VrActivity.ShortClip> clips = new ArrayList<>(VrActivity.shortsQueue);
        int idx = VrActivity.shortsQueueIndex;
        if (idx < 0 || idx >= clips.size()) return false;
        VrActivity.ShortClip clip = clips.get(idx);
        mStatus.setText(L.playing(clip.entry.name));
        playShortAt(clips, idx);
        return true;
    }

    /** Drop a path removed during VR from the folder playlists used by {@link #playEntry}. */
    private void removePendingDeletedFromPlaylists() {
        String path = VrActivity.pendingDeletedPath;
        VrActivity.pendingDeletedPath = null;
        if (path == null || path.isEmpty()) return;
        mLastOsvPlaylist.removeIf(e -> path.equals(e.path));
        mLastPhotoPlaylist.removeIf(e -> path.equals(e.path));
        // Keep in-memory VR queue consistent if playEntry rebuilds from these lists.
        for (int i = VrActivity.playQueue.size() - 1; i >= 0; i--) {
            BrowserEntry e = VrActivity.playQueue.get(i);
            if (e != null && path.equals(e.path)) {
                VrActivity.playQueue.remove(i);
                if (VrActivity.playQueueIndex > i) {
                    VrActivity.playQueueIndex--;
                } else if (VrActivity.playQueueIndex >= VrActivity.playQueue.size()) {
                    VrActivity.playQueueIndex = VrActivity.playQueue.size() - 1;
                }
            }
        }
        // Shorts clips reference the same files; a deleted source drops its clips too.
        for (int i = VrActivity.shortsQueue.size() - 1; i >= 0; i--) {
            VrActivity.ShortClip c = VrActivity.shortsQueue.get(i);
            if (c == null || c.entry == null || !path.equals(c.entry.path)) continue;
            VrActivity.shortsQueue.remove(i);
            if (VrActivity.shortsQueueIndex > i) {
                VrActivity.shortsQueueIndex--;
            } else if (VrActivity.shortsQueueIndex >= VrActivity.shortsQueue.size()) {
                VrActivity.shortsQueueIndex = VrActivity.shortsQueue.size() - 1;
            }
        }
        if (VrActivity.shortsQueue.isEmpty()) VrActivity.shortsQueueIndex = -1;
    }

    /**
     * HUD delete of a video is queued, not performed in VR: the decoder still
     * owns the file (local fd / SMB proxy) and unlinking it on the GL thread
     * used to freeze teardown, so the next video could never start. Wait for the
     * native loop to release the player, delete, then optionally play the next.
     */
    private boolean consumePendingVrDelete() {
        final BrowserEntry entry = VrActivity.pendingDeleteEntry;
        if (entry == null) return false;
        VrActivity.pendingDeleteEntry = null;
        mDeferredDelete = true;
        mStatus.setText(L.deleting());
        mIo.execute(() -> {
            // Native loop closes the player fd only after it finishes tearing down.
            if (!VrActivity.awaitNativeLoopIdle(5000)) {
                android.util.Log.w("OsvLauncher", "deferred delete: native loop still busy");
            }
            if (entry.smb) {
                // The activity may not have reached onDestroy yet; drop the old
                // stream before the server-side unlink so the handle is closed.
                SmbStreamingSession.releaseCurrent();
                // Play pipes close their sockets on helper threads. Wait for those to
                // finish (instead of a blind 300ms) so the server no longer sees a
                // handle on the file; SmbRepository.delete() still retries if another
                // holder (thumbnail handler, indexer) keeps it busy for a moment.
                SmbRepository.awaitPlayPipeCloses(1500);
                // Let the FIN reach the server so the share session is gone.
                try {
                    Thread.sleep(120);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            boolean ok = false;
            boolean denied = false;
            boolean inUse = false;
            String err = null;
            try {
                if (entry.smb) {
                    SmbRepository.get().delete(entry.path, false);
                } else {
                    File f = new File(entry.path);
                    if (f.exists() && !f.delete()) {
                        throw new IOException(L.cannotDelete(entry.name));
                    }
                }
                ok = true;
            } catch (Exception ex) {
                err = ex.getMessage();
                denied = entry.smb && SmbRepository.isAccessDenied(ex);
                inUse = entry.smb && !denied && SmbRepository.isSharingViolation(ex);
                android.util.Log.w("OsvLauncher", "deferred HUD delete failed: " + entry.path, ex);
            }
            final boolean okF = ok;
            final boolean deniedF = denied;
            final boolean inUseF = inUse;
            final String errF = err;
            runOnUiThread(() -> {
                mDeferredDelete = false;
                if (okF) {
                    VrActivity.pendingDeletedPath = entry.path;
                    removePendingDeletedFromPlaylists();
                    Toast.makeText(this, L.deletedOk(1), Toast.LENGTH_SHORT).show();
                    if (VrActivity.pendingPlayCurrent.getAndSet(false)) {
                        int idx = VrActivity.playQueueIndex;
                        if (idx >= 0 && idx < VrActivity.playQueue.size()) {
                            BrowserEntry next = VrActivity.playQueue.get(idx);
                            mStatus.setText(L.nextItem(next.name));
                            // Keep pendingBrowseReload for when the next video exits.
                            playEntry(next);
                            return;
                        }
                    }
                    VrActivity.pendingBrowseReload.set(false);
                    reload();
                } else {
                    VrActivity.pendingPlayCurrent.set(false);
                    VrActivity.pendingBrowseReload.set(false);
                    if (deniedF) {
                        mStatus.setText(L.smbNoWritePermissionTitle());
                        new android.app.AlertDialog.Builder(this)
                                .setTitle(L.smbNoWritePermissionTitle())
                                .setMessage(L.smbNoWritePermission())
                                .setPositiveButton(L.ok(), null)
                                .show();
                    } else if (inUseF) {
                        // Windows: STATUS_SHARING_VIOLATION. A Toast here is easy to miss
                        // (Quest kills it while the window switches back from VR), and the
                        // file is untouched, so explain exactly why with a dialog.
                        mStatus.setText(L.fileInUseTitle());
                        new android.app.AlertDialog.Builder(this)
                                .setTitle(L.fileInUseTitle())
                                .setMessage(L.fileInUse())
                                .setPositiveButton(L.ok(), null)
                                .show();
                    } else {
                        String extra = errF != null
                                ? (L.isZh() ? ("（" + errF + "）") : (" (" + errF + ")"))
                                : "";
                        Toast.makeText(this, L.deleteDone(0, 1, extra), Toast.LENGTH_LONG).show();
                    }
                    reload();
                }
            });
        });
        return true;
    }

    /** After HUD delete of a video: play the entry now at playQueueIndex, if any. */
    private boolean consumePendingPlayCurrent() {
        if (!VrActivity.pendingPlayCurrent.getAndSet(false)) return false;
        removePendingDeletedFromPlaylists();
        int idx = VrActivity.playQueueIndex;
        if (idx < 0 || idx >= VrActivity.playQueue.size()) {
            reload();
            return true;
        }
        BrowserEntry next = VrActivity.playQueue.get(idx);
        mStatus.setText(L.nextItem(next.name));
        playEntry(next);
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Do NOT release SMB here — VrActivity.onStop owns teardown. Releasing
        // early races with the still-stopping decoder and can wedge the next open.
        if (mDeferredDelete) return;
        if (consumePendingVrDelete()) return;
        final boolean reloadBrowse = VrActivity.pendingBrowseReload.getAndSet(false);
        if (consumePendingAdjacentPlay() || consumePendingShortLoopNext() || consumePendingPlayCurrent()) {
            return;
        }
        if (reloadBrowse) {
            removePendingDeletedFromPlaylists();
            reload();
            return;
        }
        Uri uri = intent.getData();
        if (uri != null && Intent.ACTION_VIEW.equals(intent.getAction())) {
            SmbStreamingSession.releaseCurrent();
            playUri(uri);
            return;
        }
        // Coming back from VR used to reload immediately. A browse socket that
        // died while playing then failed the list and fell through to a LAN scan.
        if (mFileList != null && mMode == MODE_SMB && mSmbHost != null
                && !SmbRepository.get().isConnected()) {
            mStatus.setText(L.restoringSmb());
            final String host = mSmbHost;
            mIo.execute(() -> {
                try {
                    SharedPreferences sp = getPrefs();
                    SmbRepository.get().connect(host,
                            SmbCredentials.user(sp, host),
                            SmbCredentials.pass(sp, host), "");
                    runOnUiThread(() -> {
                        if (host.equals(mSmbHost)) reload();
                    });
                } catch (Exception e) {
                    android.util.Log.w("OsvSmb", "resume reconnect failed: " + e.getMessage());
                    runOnUiThread(() -> mStatus.setText(L.smbReconnectFailed(e.getMessage())));
                }
            });
            return;
        }
        if (mFileList != null) {
            reload();
        }
    }

    /** Transport/session failures, as opposed to a missing path. */
    private static boolean isSmbLinkError(Throwable e) {
        while (e != null) {
            if (e instanceof java.net.SocketException
                    || e instanceof java.net.SocketTimeoutException) {
                return true;
            }
            String m = e.getMessage() != null ? e.getMessage() : "";
            if (m.contains("未连接 SMB")
                    || m.contains("Connection reset")
                    || m.contains("Broken pipe")
                    || m.contains("Software caused connection abort")
                    || m.contains("timed out")
                    || m.contains("Timeout")) {
                return true;
            }
            e = e.getCause();
        }
        return false;
    }
}
