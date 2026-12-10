package com.vrcam.osvplayer;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * App UI language (English / Simplified Chinese).
 * Before the user picks one in Settings, follows the system language:
 * Chinese locales → zh, everything else → en.
 */
public final class AppLang {
    public static final String EN = "en";
    public static final String ZH = "zh";
    private static final String PREFS = "osv_launcher";
    private static final String KEY = "ui_lang";

    private final boolean zh;

    private AppLang(boolean zh) {
        this.zh = zh;
    }

    public static AppLang of(Context ctx) {
        return new AppLang(isZh(ctx));
    }

    public static boolean isZh(Context ctx) {
        return ZH.equals(get(ctx));
    }

    /** Effective UI language: saved preference, or {@link #systemDefault()} if unset. */
    public static String get(Context ctx) {
        if (ctx == null) return systemDefault();
        SharedPreferences sp = prefs(ctx);
        if (!sp.contains(KEY)) return systemDefault();
        String v = sp.getString(KEY, null);
        if (ZH.equals(v)) return ZH;
        if (EN.equals(v)) return EN;
        return systemDefault();
    }

    /** Chinese system locales → {@link #ZH}, otherwise {@link #EN}. */
    public static String systemDefault() {
        Locale loc = Locale.getDefault();
        String lang = loc != null ? loc.getLanguage() : "";
        if (lang != null && lang.toLowerCase(Locale.US).startsWith("zh")) return ZH;
        return EN;
    }

    public static void set(Context ctx, String lang) {
        if (ctx == null) return;
        String v = ZH.equals(lang) ? ZH : EN;
        prefs(ctx).edit().putString(KEY, v).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isZh() {
        return zh;
    }

    public String navLocal() {
        return zh ? "本地视频" : "Local";
    }

    public String navSmb() {
        return "SMB";
    }

    public String navFav() {
        return zh ? "我的收藏" : "Favorites";
    }

    public String navShorts() {
        return zh ? "精选片段" : "Shorts";
    }

    public String navSettings() {
        return zh ? "设置" : "Settings";
    }

    public String navAbout() {
        return zh ? "关于" : "About";
    }

    public String preparing() {
        return zh ? "正在准备…" : "Preparing…";
    }

    public String up() {
        return zh ? "上级" : "Up";
    }

    public String sort() {
        return zh ? "排序" : "Sort";
    }

    public String refresh() {
        return zh ? "刷新" : "Refresh";
    }

    public String select() {
        return zh ? "选择" : "Select";
    }

    public String delete() {
        return zh ? "删除" : "Delete";
    }

    public String cancel() {
        return zh ? "取消" : "Cancel";
    }

    public String add() {
        return zh ? "添加" : "Add";
    }

    public String openingSelected() {
        return zh ? "正在打开所选文件…" : "Opening selected file…";
    }

    public String aboutTitle() {
        return zh ? "关于 / 使用说明" : "About / User guide";
    }

    public String guideLoadFailed() {
        return zh ? "无法加载使用说明" : "Could not load the user guide";
    }

    public String settingsTitle() {
        return zh ? "设置" : "Settings";
    }

    public String language() {
        return zh ? "语言" : "Language";
    }

    public String languageHint() {
        return zh ? "界面显示语言" : "App display language";
    }

    public String langEnglish() {
        return "English";
    }

    public String langChinese() {
        return "中文";
    }

    public String slowMoFi() {
        return zh ? "慢放插帧算法" : "Slow-mo interpolation";
    }

    public String slowMoFiHint() {
        return zh ? "仅 0.2x 慢放时生效" : "Applies only at 0.2x slow-mo";
    }

    public String slowMoFiOff() {
        return zh ? "无插帧" : "Off";
    }

    public String slowMoFiCrossfade() {
        return zh ? "平滑叠化" : "Crossfade";
    }

    public String rebuildIndex() {
        return zh ? "重建视频索引" : "Rebuild video index";
    }

    public String rebuildIndexHint() {
        return zh
                ? "视频移动或改名后，扫描已登录的 SMB 目录，让精选片段重新找到原视频"
                : "After moving/renaming videos, scan logged-in SMB shares so shorts find their source again";
    }

    public String rebuildIndexButton() {
        return zh ? "重建索引" : "Rebuild";
    }

    public String rebuildIndexConfirm() {
        return zh
                ? "将扫描所有已登录 SMB 主机上的视频文件（读取前 128K 计算 UID），可能需要一些时间。现在开始？"
                : "This scans video files on every logged-in SMB host (reads the first 128 KiB for the UID) and can take a while. Start now?";
    }

    public String rebuildIndexRunning() {
        return zh ? "正在重建索引…" : "Rebuilding index…";
    }

    public String rebuildIndexProgress(int scanned, int updated) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "正在重建索引：已扫描 %d 个视频，更新 %d 条", scanned, updated);
        }
        return String.format(java.util.Locale.US, "Rebuilding index: %d videos scanned, %d updated", scanned, updated);
    }

    public String rebuildIndexNoHosts() {
        return zh
                ? "没有已登录的 SMB 主机。请先在 SMB 页登录一次。"
                : "No logged-in SMB hosts. Connect once on the SMB page first.";
    }

    public String rebuildIndexDone(int scanned, int updated, int missing) {
        if (zh) {
            return String.format(java.util.Locale.CHINA,
                    "索引重建完成。\n扫描视频：%d\n更新精选片段记录：%d\n仍未找到：%d",
                    scanned, updated, missing);
        }
        return String.format(java.util.Locale.US,
                "Index rebuild finished.\nVideos scanned: %d\nShort records updated: %d\nStill missing: %d",
                scanned, updated, missing);
    }

    public String rebuildIndexFailed(String detail) {
        return zh ? ("重建索引失败：" + detail) : ("Index rebuild failed: " + detail);
    }

    public String exitTitle() {
        return zh ? "退出应用" : "Exit";
    }

    public String exitMessage() {
        return zh ? "确定要退出 MemoVR Player 吗？" : "Exit MemoVR Player?";
    }

    public String yes() {
        return zh ? "是" : "Yes";
    }

    public String no() {
        return zh ? "否" : "No";
    }

    public String favRoot() {
        return zh ? "我的收藏" : "Favorites";
    }

    public String favVideos() {
        return zh ? "视频" : "Videos";
    }

    public String favPhotos() {
        return zh ? "照片" : "Photos";
    }

    public String favRootStatus() {
        return zh ? "我的收藏 · 视频 / 照片" : "Favorites · Videos / Photos";
    }

    public String favPathVideos() {
        return zh ? "我的收藏 / 视频" : "Favorites / Videos";
    }

    public String favPathPhotos() {
        return zh ? "我的收藏 / 照片" : "Favorites / Photos";
    }

    public String loadingFav() {
        return zh ? "正在加载收藏…" : "Loading favorites…";
    }

    public String favCount(boolean videos, int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "收藏%s %d 项",
                    videos ? "视频" : "照片", n);
        }
        return String.format(java.util.Locale.US, "%d %s", n, videos ? "videos" : "photos");
    }

    public String atFavorites() {
        return zh ? "已在我的收藏" : "Already in Favorites";
    }

    public String shortsTitle() {
        return zh ? "精选片段" : "Shorts";
    }

    public String loadingShorts() {
        return zh ? "正在加载精选片段…" : "Loading shorts…";
    }

    public String shortsCount(int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "%d 个精选片段", n);
        }
        return String.format(java.util.Locale.US, "%d short(s)", n);
    }

    public String emptyShorts() {
        return zh
                ? "还没有精选片段。播放视频时按住扳机即可标记。"
                : "No shorts yet. Hold the trigger while a video plays to mark one.";
    }

    public String shortMissing() {
        return zh
                ? "原视频未找到，请在设置中重建索引。"
                : "Source video not found; rebuild the index in Settings.";
    }

    public String shortDeleted() {
        return zh ? "已删除精选片段" : "Short deleted";
    }

    public String hudShortDeleteTitle() {
        return zh ? "删除精选片段" : "Delete short";
    }

    public String hudShortDeleteConfirm() {
        return zh
                ? "确定删除这段精选片段？此操作不可恢复。"
                : "Delete this short? This cannot be undone.";
    }

    public String atStorageRoot() {
        return zh ? "已在存储根目录" : "Already at storage root";
    }

    public String atExternalRoot() {
        return zh ? "已在外部存储根目录" : "Already at external storage root";
    }

    public String atLanHosts() {
        return zh ? "已在局域网主机列表" : "Already at LAN host list";
    }

    public String usbLabel() {
        return zh ? "U盘" : "USB";
    }

    public String externalStorage() {
        return zh ? "外部存储" : "External";
    }

    public String localLabel() {
        return zh ? "本地" : "Local";
    }

    public String localListStatus(String label, int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA,
                    "%s %d 项（文件夹、.osv、.mp4、.jpg、.png）", label, n);
        }
        return String.format(java.util.Locale.US,
                "%s · %d items (folders, .osv, .mp4, .jpg, .png)", label, n);
    }

    public String smbListStatus(int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA,
                    "SMB %d 项（文件夹、.osv、.mp4、.jpg、.png）", n);
        }
        return String.format(java.util.Locale.US,
                "SMB · %d items (folders, .osv, .mp4, .jpg, .png)", n);
    }

    public String savedAccount() {
        return zh ? "已保存账号" : "Saved account";
    }

    public String tapToConnect() {
        return zh ? "点击连接" : "Tap to connect";
    }

    public String batchDelete() {
        return zh ? "批量删除" : "Delete";
    }

    public String previousItem(String name) {
        return zh ? ("上一个: " + name) : ("Previous: " + name);
    }

    public String adjacentItem(boolean next, String name) {
        return next ? nextItem(name) : previousItem(name);
    }

    public String noOnlineHostsHint() {
        return zh
                ? ("当前没有在线的 SMB 主机（已保存账号的离线主机不会显示）。"
                + "若开着 Clash：请开启「绕过局域网/私有地址」，或点「添加」手动输入 IP")
                : ("No online SMB hosts (saved offline hosts stay hidden). "
                + "If using a VPN/Clash: bypass LAN/private addresses, or tap Add and enter the IP");
    }

    public String needAllFilesAccess() {
        return zh
                ? "需要「所有文件访问」权限才能打开本地 .osv，正在打开系统设置…"
                : "All-files access is required for local .osv. Opening system settings…";
    }

    public String toastEnableAllFiles() {
        return zh
                ? "请开启「允许访问所有文件」后返回应用"
                : "Enable “Allow access to all files”, then return to the app";
    }

    public String cannotOpenPermSettings() {
        return zh
                ? "无法打开权限设置，请在系统设置中允许所有文件访问"
                : "Could not open permission settings. Allow all-files access in system settings";
    }

    public String stillNoAllFiles() {
        return zh
                ? "仍无所有文件访问权限，本地 .osv 可能无法打开（SMB 不受影响）"
                : "Still no all-files access; local .osv may fail (SMB is unaffected)";
    }

    public String missingAllFiles() {
        return zh
                ? "缺少所有文件访问权限，无法打开本地文件"
                : "Missing all-files access; cannot open local files";
    }

    public String extStorageUnavailable() {
        return zh ? "外部存储不可用" : "External storage unavailable";
    }

    public String extStorageGone() {
        return zh ? "外部存储已断开，已回到本地" : "External storage disconnected; back to Local";
    }

    public String addSmbTitle() {
        return zh ? "手动添加 SMB 主机" : "Add SMB host";
    }

    public String hostIpHint() {
        return zh ? "主机 IP，如 192.168.3.20" : "Host IP, e.g. 192.168.3.20";
    }

    public String username() {
        return zh ? "用户名" : "Username";
    }

    public String password() {
        return zh ? "密码" : "Password";
    }

    public String credTip() {
        return zh
                ? "账号和密码会记住；主机离线时不出现在列表里，上线后自动显示"
                : "Credentials are saved. Offline hosts stay hidden until they come back online";
    }

    public String connecting(String host) {
        return zh ? ("正在连接 " + host + " …") : ("Connecting to " + host + "…");
    }

    public String shareCount(String host, int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "%s · %d 个共享", host, n);
        }
        return String.format(java.util.Locale.US, "%s · %d shares", host, n);
    }

    public String connectFailed(String detail) {
        return zh ? ("连接失败: " + detail) : ("Connection failed: " + detail);
    }

    public String toastConnectFailed() {
        return zh
                ? "连接失败，请检查账号或重新输入"
                : "Connection failed. Check credentials or try again";
    }

    public String lastDirUnavailable() {
        return zh ? "上次目录不可用，已回到存储根目录" : "Last folder unavailable; back at storage root";
    }

    public String listingLocal() {
        return zh ? "正在列出本地文件夹…" : "Listing local folders…";
    }

    public String listingExternal() {
        return zh ? "正在列出外部存储…" : "Listing external storage…";
    }

    public String listingShares() {
        return zh ? "正在列出共享…" : "Listing shares…";
    }

    public String listingSmb() {
        return zh ? "正在列出 SMB…" : "Listing SMB…";
    }

    public String smbInterrupted() {
        return zh ? "SMB 连接中断，请再打开一次目录" : "SMB connection lost; open the folder again";
    }

    public String listSharesFailed(String detail) {
        return zh ? ("列出共享失败: " + detail) : ("List shares failed: " + detail);
    }

    public String lastPlaceUnavailableHosts() {
        return zh ? "上次位置不可用，已回到主机列表" : "Last location unavailable; back at host list";
    }

    public String smbInterruptedDetail(String detail) {
        return zh ? ("SMB 连接中断: " + detail) : ("SMB connection lost: " + detail);
    }

    public String lastDirUnavailableShares() {
        return zh ? "上次目录不可用，已回到共享列表" : "Last folder unavailable; back at share list";
    }

    public String scanningLan() {
        return zh ? "正在扫描局域网 SMB…" : "Scanning LAN for SMB…";
    }

    public String lan() {
        return zh ? "局域网" : "LAN";
    }

    public String scanningLanDetail() {
        return zh
                ? "正在扫描局域网 SMB (Wi‑Fi / 445)…"
                : "Scanning LAN for SMB (Wi‑Fi / port 445)…";
    }

    public String scanningFound(String found, int done, int total) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "扫描中 · 发现 %s（%d/%d）",
                    found, done, total);
        }
        return String.format(java.util.Locale.US, "Scanning · found %s (%d/%d)",
                found, done, total);
    }

    public String scanningProgress(int done, int total) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "扫描 Wi‑Fi 局域网 %d/%d …", done, total);
        }
        return String.format(java.util.Locale.US, "Scanning Wi‑Fi LAN %d/%d…", done, total);
    }

    public String confirmingSavedHosts() {
        return zh ? "正在确认已保存主机是否在线…" : "Checking saved hosts…";
    }

    public String noOnlineHosts() {
        return zh
                ? "当前没有在线的 SMB 主机（已保存账号的离线主机不会显示）。"
                : "No online SMB hosts (saved offline hosts stay hidden).";
    }

    public String foundHosts(int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "发现 %d 台 SMB 主机", n);
        }
        return String.format(java.util.Locale.US, "Found %d SMB host(s)", n);
    }

    public String emptyFavVideos() {
        return zh ? "还没有收藏的视频" : "No favorite videos yet";
    }

    public String emptyFavPhotos() {
        return zh ? "还没有收藏的照片" : "No favorite photos yet";
    }

    public String emptyFolder() {
        return zh ? "此目录下没有文件夹、视频或图片" : "No folders, videos, or image files here";
    }

    public String share() {
        return zh ? "共享" : "Share";
    }

    public String sharedFolder() {
        return zh ? "共享文件夹" : "Shared folder";
    }

    public String favoritesFolder() {
        return zh ? "收藏夹" : "Favorites";
    }

    public String folder() {
        return zh ? "文件夹" : "Folder";
    }

    public String noDeletable() {
        return zh ? "当前列表没有可删除项" : "Nothing deletable in this list";
    }

    public String selectToDelete() {
        return zh ? "选择要删除的项" : "Select items to delete";
    }

    public String tapThenDelete() {
        return zh ? "点选项目，再点删除" : "Tap items, then Delete";
    }

    public String deleteWithCount(int n) {
        if (n <= 0) return delete();
        return zh ? ("删除" + n) : ("Delete " + n);
    }

    public String itemCount(int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "%d 项", n);
        }
        return String.format(java.util.Locale.US, "%d item(s)", n);
    }

    public String selectedCount(int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "已选 %d 项", n);
        }
        return String.format(java.util.Locale.US, "%d selected", n);
    }

    public String ok() {
        return zh ? "确定" : "OK";
    }

    public String open() {
        return zh ? "打开" : "Open";
    }

    public String connect() {
        return zh ? "连接" : "Connect";
    }

    public String connectHostTitle(String host) {
        return zh ? ("连接 " + host) : ("Connect " + host);
    }

    public boolean looksLikeSelectPrompt(String status) {
        if (status == null) return false;
        return status.contains("点选") || status.contains("已选")
                || status.contains("Tap items") || status.contains("Select items")
                || status.contains("selected");
    }

    public String confirmDeleteFolder(String name) {
        return zh
                ? ("确定删除文件夹「" + name + "」及其全部内容？此操作不可恢复。")
                : ("Delete folder \"" + name + "\" and everything inside? This cannot be undone.");
    }

    public String confirmDeleteFile(String name) {
        return zh
                ? ("确定删除「" + name + "」？此操作不可恢复。")
                : ("Delete \"" + name + "\"? This cannot be undone.");
    }

    /** Delete confirmation when the current item has no display name. */
    public String confirmDeleteCurrent() {
        return zh
                ? "确定删除此文件？此操作不可恢复。"
                : "Delete this file? This cannot be undone.";
    }

    public String selectFirst() {
        return zh ? "请先选择要删除的项" : "Select items to delete first";
    }

    public String confirmDeleteMany(int n, boolean hasFolder) {
        if (zh) {
            return hasFolder
                    ? String.format(java.util.Locale.CHINA,
                    "确定删除已选的 %d 项（含文件夹）？此操作不可恢复。", n)
                    : String.format(java.util.Locale.CHINA,
                    "确定删除已选的 %d 项？此操作不可恢复。", n);
        }
        return hasFolder
                ? String.format(java.util.Locale.US,
                "Delete %d selected item(s) (including folders)? This cannot be undone.", n)
                : String.format(java.util.Locale.US,
                "Delete %d selected item(s)? This cannot be undone.", n);
    }

    public String deleting() {
        return zh ? "正在删除…" : "Deleting…";
    }

    public String cannotDelete(String name) {
        return zh ? ("无法删除 " + name) : ("Could not delete " + name);
    }

    /** SMB share is read-only / ACL denies write — dialog title. */
    public String smbNoWritePermissionTitle() {
        return zh ? "权限不足" : "Permission denied";
    }

    /** SMB share is read-only / ACL denies write — dialog body / status line. */
    public String smbNoWritePermission() {
        return zh
                ? "请在电脑上为该共享文件夹设置「读写」权限后再删除。"
                : "Set the SMB share to Read/Write on the PC, then try deleting again.";
    }

    /** Delete refused because another program still has the file open — dialog title. */
    public String fileInUseTitle() {
        return zh ? "文件被占用" : "File in use";
    }

    /**
     * Delete refused because another program still has the file open — dialog body.
     * Windows answers STATUS_SHARING_VIOLATION; the usual culprits are a download
     * client still seeding, a media player, or a preview/thumbnail handler.
     */
    public String fileInUse() {
        return zh
                ? "该文件正被电脑上的其它程序占用（例如下载工具仍在做种、播放器或预览窗口），"
                + "请关闭占用它的程序后再删除。"
                : "Another program on the PC still has this file open (download client seeding, "
                + "media player or preview window). Close it, then delete again.";
    }

    public String deletedOk(int n) {
        if (zh) {
            return String.format(java.util.Locale.CHINA, "已删除 %d 项", n);
        }
        return String.format(java.util.Locale.US, "Deleted %d item(s)", n);
    }

    public String deleteDone(int ok, int fail, String extra) {
        if (zh) {
            return String.format(java.util.Locale.CHINA,
                    "删除完成：成功 %d，失败 %d%s", ok, fail, extra == null ? "" : extra);
        }
        return String.format(java.util.Locale.US,
                "Delete finished: %d ok, %d failed%s", ok, fail, extra == null ? "" : extra);
    }

    public String cacheHitPlaying() {
        return zh ? "本地缓存命中，正在播放…" : "Local cache hit; starting playback…";
    }

    public String openingSmbStream(boolean cacheOff) {
        if (zh) {
            return cacheOff
                    ? "正在打开 SMB 流式播放（缓存已关闭）…"
                    : "正在打开 SMB 流式播放…";
        }
        return cacheOff
                ? "Opening SMB stream (cache off)…"
                : "Opening SMB stream…";
    }

    public String playing(String name) {
        return zh ? ("播放: " + name) : ("Playing: " + name);
    }

    public String smbPlayFailed(String detail) {
        return zh ? ("SMB 播放失败: " + detail) : ("SMB playback failed: " + detail);
    }

    public String cannotPlay(String detail) {
        return zh ? ("无法播放: " + detail) : ("Cannot play: " + detail);
    }

    public String cannotOpenFile() {
        return zh ? "无法打开文件" : "Cannot open file";
    }

    public String openFailed(String detail) {
        return zh ? ("打开失败: " + detail) : ("Open failed: " + detail);
    }

    public String endingPrevious() {
        return zh ? "正在结束上一段播放…" : "Finishing previous playback…";
    }

    public String previousStillRunning() {
        return zh ? "上一段播放尚未结束，请稍后再试" : "Previous playback still ending; try again";
    }

    public String toastTryLater() {
        return zh ? "请稍后再打开视频" : "Try opening the video again shortly";
    }

    public String nextItem(String name) {
        return zh ? ("下一个: " + name) : ("Next: " + name);
    }

    public String restoringSmb() {
        return zh ? "正在恢复 SMB 连接…" : "Restoring SMB connection…";
    }

    public String smbReconnectFailed(String detail) {
        return zh ? ("SMB 重连失败: " + detail) : ("SMB reconnect failed: " + detail);
    }

    public static String sortLabelFor(String id, boolean zh) {
        return new AppLang(zh).sortLabel(id);
    }

    /** Sort menu labels keyed by id (name:asc, …). */
    public String sortLabel(String id) {
        if (id == null) id = "";
        switch (id) {
            case "name:asc":
                return zh ? "名称 A→Z" : "Name A→Z";
            case "name:desc":
                return zh ? "名称 Z→A" : "Name Z→A";
            case "ctime:desc":
                return zh ? "创建时间 新→旧" : "Created newest";
            case "ctime:asc":
                return zh ? "创建时间 旧→新" : "Created oldest";
            case "mtime:desc":
                return zh ? "修改时间 新→旧" : "Modified newest";
            case "mtime:asc":
                return zh ? "修改时间 旧→新" : "Modified oldest";
            case "atime:desc":
                return zh ? "访问时间 新→旧" : "Accessed newest";
            case "atime:asc":
                return zh ? "访问时间 旧→新" : "Accessed oldest";
            case "size:desc":
                return zh ? "大小 大→小" : "Size large→small";
            case "size:asc":
                return zh ? "大小 小→大" : "Size small→large";
            default:
                return id;
        }
    }

    public static final String[] SORT_IDS = {
            "name:asc", "name:desc",
            "ctime:desc", "ctime:asc",
            "mtime:desc", "mtime:asc",
            "atime:desc", "atime:asc",
            "size:desc", "size:asc",
    };
}
