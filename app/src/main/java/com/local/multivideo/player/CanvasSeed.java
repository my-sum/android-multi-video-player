package com.local.multivideo.player;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Ultra-compact portable canvas data for local offline app-to-app sharing.
 *
 * <p>Wire format: {@code M:} + safe ASCII Base85 of:
 * {@code [envelopeByte(version=2 | compMode), crc8, payload...]}
 * where payload uses shared host/URL/title/UA pools, URL path front-coding,
 * 1-byte uniform-grid layout detection, 1-byte (0.5%) custom geometry quantization,
 * bit-packed flags/headers, and best-of-3 compression (uncompressed vs raw Deflate L9
 * with an expanded app-shared preset dictionary vs plain raw Deflate L9).</p>
 *
 * <p>Never serialize a local VideoSource, its id, posterUrl, or auth/cookie headers.</p>
 */
record CanvasSeed(List<Window> windows) {
    static final String PREFIX = "M:";
    static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    static final String DEFAULT_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private static final int MAX_TEXT = 96 * 1024;
    private static final int MAX_RAW = 128 * 1024;
    private static final int VERSION = 2;

    // Compression modes stored in envelope bits 3..4
    private static final int COMP_RAW = 0;
    private static final int COMP_DEFLATE_DICT = 1;
    private static final int COMP_DEFLATE_PLAIN = 2;

    // Canvas header flags
    private static final int HDR_HAS_PLAYBACK = 1 << 4;
    private static final int HDR_HAS_GROUP = 1 << 5;
    private static final int HDR_CUSTOM_LAYERS = 1 << 6;
    private static final int HDR_UNIFORM_GRID = 1 << 7;

    // Pool flags
    private static final int POOL_HAS_TITLES = 1;
    private static final int POOL_HAS_UAS = 1 << 1;

    // URL entry flags
    private static final int URL_HTTPS = 1;
    private static final int URL_SAME_HOST = 1 << 1;
    private static final int URL_HAS_PREFIX = 1 << 2;

    // Window flags
    private static final int WIN_PAGE_ONLY = 1;
    private static final int WIN_HAS_PAGE_URL = 1 << 1;
    private static final int WIN_HAS_TITLE = 1 << 2;
    private static final int WIN_HAS_HEADERS = 1 << 3;
    private static final int WIN_HAS_EXTRA = 1 << 4;

    // Window extra geometry/transform/hint flags (only present when WIN_HAS_EXTRA is set)
    private static final int EXT_HAS_HEIGHT = 1 << 3;
    private static final int EXT_CUSTOM_TRANSFORM = 1 << 4;
    private static final int EXT_HAS_MATCH_HINT = 1 << 5;

    // Header modes
    private static final int REF_NONE = 0;
    private static final int REF_PAGE_URL = 1;
    private static final int REF_PAGE_ORIGIN_SLASH = 2;
    private static final int REF_CUSTOM = 3;

    private static final int ORG_NONE = 0;
    private static final int ORG_PAGE = 1;
    private static final int ORG_REFERER = 2;
    private static final int ORG_CUSTOM = 3;

    private static final int UA_DEFAULT_MOBILE = 0;
    private static final int UA_DESKTOP = 1;
    private static final int UA_CUSTOM = 2;

    // Playback flags
    private static final int PB_AUDIBLE = 1;
    private static final int PB_CUSTOM_VOLUME = 1 << 1;
    private static final int PB_CUSTOM_SPEED = 1 << 2;
    private static final int PB_HAS_POSITION = 1 << 3;
    private static final int PB_HAS_LOOP = 1 << 4;
    private static final int PB_IN_GROUP = 1 << 5;
    private static final int PB_LEADER = 1 << 6;

    // 0.5% resolution (0..200 fits in 1 byte; exact for 0, .05, .1, .18, .25, .33, .42, .5, .64, .75, 1.0)
    private static final int RATIO_SCALE = 200;
    private static final int ASPECT_SCALE = 1_000;
    private static final float[] ASPECT_PRESETS = {
            16f / 9f, 9f / 16f, 4f / 3f, 3f / 4f, 1f, 21f / 9f, 2f
    };

    private static final String[] MIME_PRESETS = {
            null,
            "application/x-mpegURL",
            "application/dash+xml",
            "video/mp4",
            "video/webm",
            "video/x-matroska",
            "video/mp2t"
    };

    // Offsets are entered as signed ints. Rebasing a subset may span the full difference.
    private static final long MAX_OFFSET = (long) Integer.MAX_VALUE - Integer.MIN_VALUE;

    /**
     * 85 printable ASCII characters, excluding whitespace, quotes (" ' `), backslash (\),
     * angle brackets (< >), and markdown emphasis (* _ ~).
     */
    static final String BASE85_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()+,-./:;=?@[]^{|}";
    private static final int[] BASE85_DECODE = new int[128];

    /**
     * Expanded app-shared static preset dictionary for raw Deflate (~3.6 KB, zero wire overhead).
     * Ordered with highest-frequency patterns closest to the end for shortest LZ77 distances.
     */
    private static final byte[] PRESET_DICT = (
            // Common User-Agent & MIME strings
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) (Linux; Android 15; Pixel 8) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                    + "application/x-mpegURLapplication/dash+xmlapplication/vnd.apple.mpegurl"
                    + "video/mp4video/webmvideo/x-matroskavideo/mp2tvideo/quicktime"
            // Common Chinese video title fragments
                    + "高清超清蓝光原画完整版无删减在线观看免费观看中字中文字幕双语国语粤语英语日语韩语"
                    + "电影电视剧动漫番剧综艺纪录片直播回放剪辑合集片段预告花絮解说测评教程"
                    + "第一季第二季第三季第一集第二集第三集第1集第2集第3集第4集全集大结局更新至"
                    + "视频频道主页推荐热门最新精选排行榜"
            // Common JWT / CloudFront / Akamai / Tencent / Ali / CDN signing params
                    + "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9"
                    + "Policy=Signature=Key-Pair-Id=CloudFront-Policy=CloudFront-Signature="
                    + "X-Amz-Algorithm=X-Amz-Credential=X-Amz-Date=X-Amz-Expires=X-Amz-Signature="
                    + "auth_key=hdnts=hdnea=wsSecret=wsTime=txSecret=txTime=verify=nonce=timestamp="
                    + "access_token=refresh_token=session_id=client_id=device_id=app_id=user_id="
                    + "quality=resolution=format=codec=bitrate=lang=sub=subtitle=autoplay=muted="
            // Common codecs, qualities, dates, numbers
                    + "avc1hevc1h264h265vp9av1aacmp4a2160p1440p1080p720p540p480p360p240p4kuhdfhdhd"
                    + "2020/2021/2022/2023/2024/2025/2026/2027/01/02/03/04/05/06/07/08/09/10/11/12/"
                    + "season1/season2/season3/ep01ep02ep03ep04ep05ep06ep07ep08ep09ep10"
            // Mainstream video platforms & CDN host patterns
                    + "m.bilibili.comwww.bilibili.comb23.tvupos-sz-mirrorbilivideo.comhdslb.com"
                    + "m.youtube.comwww.youtube.comyoutu.begooglevideo.comytimg.com"
                    + "www.tiktok.comwww.douyin.comv.douyin.comdouyinvod.combytecdn.cnibytedtos.com"
                    + "vimeo.complayer.vimeo.comvimeocdn.comdailymotion.comtwitch.tvttvnw.net"
                    + "x.comtwitter.comvideo.twimg.cominstagram.comcdninstagram.comfacebook.comfbcdn.net"
                    + "reddit.comv.redd.itweibo.comf.video.weibocdn.comxiaohongshu.comxhscdn.com"
                    + "v.qq.comiqiyi.comyouku.commgtv.comacfun.cnnicovideo.jpodysee.comrumble.comkick.com"
                    + "cloudfront.netakamaihd.netakamaized.netfastly.netamazonaws.comcloudflarestream.com"
                    + "aliyuncs.commyqcloud.combaidubce.comqiniucdn.comb-cdn.netbunnycdn.com"
                    + "cdn01.cdn02.cdn03.cdn04.cdn1.cdn2.cdn3.edge1.edge2.node1.node2.vod1.vod2."
            // Common TLDs and subdomains
                    + ".co.uk.com.cn.com.tw.com.hk.co.jp.co.kr.edu.gov"
                    + ".info.club.fun.online.site.dev.app.hk.tw.ru.fr.de.uk.kr.jp.co"
                    + ".pro.live.vip.top.xyz.me.cc.io.tv.cn.org.net.com"
                    + "static.assets.img.image.media.stream.hls.vod.video.videos.play.player.m.www."
            // Common URL paths & query keys (hottest at the end)
                    + "/uploads//files//content//static//assets//storage//bucket//object//public/"
                    + "/api//v1//v2//v3//embed//iframe//player//channel//playlist//series//anime//movie//movies/"
                    + "/clip//clips//short//shorts//reel//reels//episode//episodes//season/"
                    + "/mp4//m3u8//ts//seg//segment//chunk//live//vod//cdn//media//stream//dash//hls/"
                    + "/play//watch?v=/watch//videos//video/"
                    + "?p=&p=?ep=&ep=?vid=&vid=?uid=&uid=?ts=&ts=?id=&id=?v=&v=?t=&t="
                    + "?hash=&hash=?md5=&md5=?auth=&auth=?key=&key=?exp=&exp=?expire=&expire=?expires=&expires="
                    + "?sig=&sig=?sign=&sign=?token=&token="
                    + "manifest.mpdchunklist.m3u8playlist.m3u8mixed.m3u8master.m3u8index.m3u8main.m3u8"
                    + "init.mp4play.mp4stream.mp4video.mp4_1080p_720p_480p"
                    + ".m4s.ts.mkv.webm.mpd.mp4.m3u8.com/.net/.org/https://http://"
    ).getBytes(StandardCharsets.UTF_8);

    static {
        Arrays.fill(BASE85_DECODE, -1);
        for (int i = 0; i < BASE85_ALPHABET.length(); i++) {
            BASE85_DECODE[BASE85_ALPHABET.charAt(i)] = i;
        }
    }

    CanvasSeed {
        windows = List.copyOf(windows);
        require(CanvasLimit.valid(windows.size()));
        var layers = new HashSet<Integer>();
        int members = 0, leaders = 0;
        for (Window window : windows) {
            require(layers.add(window.layer));
            Playback state = window.playback;
            require((state == null) == (windows.get(0).playback == null));
            if (state == null) continue;
            if (state.offset != null) members++;
            if (state.leader) leaders++;
        }
        require(members == 0 ? leaders == 0 : members >= 2 && leaders == 1);
    }

    boolean hasPlayback() {
        return windows.get(0).playback != null;
    }

    boolean hasGroup() {
        return windows.stream().anyMatch(w -> w.playback != null && w.playback.leader);
    }

    boolean hasPageOnly() {
        return windows.stream().anyMatch(w -> w.source.isPageOnly());
    }

    record Media(String uri, String title, String mimeType, String pageUrl, String matchHint,
                 Map<String, String> headers) {
        Media {
            if (uri != null) {
                require(isWebUrl(uri));
                if (!isWebUrl(pageUrl)) pageUrl = null;
                matchHint = null;
            } else {
                require(isWebUrl(pageUrl));
                if (matchHint != null) {
                    matchHint = matchHint.trim();
                    if (matchHint.isEmpty()) {
                        matchHint = null;
                    } else {
                        require(matchHint.length() <= 64 && singleLine(matchHint));
                    }
                }
            }
            if (title == null || title.isBlank()) {
                title = defaultTitle(uri != null ? uri : pageUrl);
            } else {
                title = title.trim();
            }
            require(!title.isBlank() && title.length() <= 4096);
            if (mimeType != null && mimeType.isBlank()) mimeType = null;
            require(mimeType == null || (mimeType.length() <= 256 && singleLine(mimeType)));
            var safe = new LinkedHashMap<String, String>();
            if (headers != null) {
                for (var entry : headers.entrySet()) {
                    String value = entry.getValue();
                    if (value == null || value.isBlank() || !singleLine(value)) continue;
                    String name = entry.getKey();
                    if ("User-Agent".equalsIgnoreCase(name) && value.length() <= 2048) {
                        if (!isDefaultMobileUa(value)) {
                            safe.put("User-Agent", value);
                        }
                    } else if ("Referer".equalsIgnoreCase(name) && isWebUrl(value)) {
                        // VideoSniffer.resolveLiveHeaders automatically fills Referer=pageUrl when absent.
                        if (pageUrl == null || !value.equals(pageUrl)) {
                            safe.put("Referer", value);
                        }
                    } else if ("Origin".equalsIgnoreCase(name) && isWebUrl(value)) {
                        safe.put("Origin", value);
                    }
                }
            }
            headers = Map.copyOf(safe);
        }

        boolean isPageOnly() {
            return uri == null;
        }

        String displayHost() {
            return URI.create(uri != null ? uri : pageUrl).getHost();
        }
    }

    // Store the box independently of the video aspect so rows still fit on a wider screen.
    record Window(Media source, float xRatio, float yRatio, float widthRatio, float heightRatio,
                  float aspectRatio, int layer, VideoTransform transform, Playback playback) {
        Window {
            require(source != null && transform != null
                    && xRatio >= 0 && xRatio <= 1 && yRatio >= 0 && yRatio <= 1
                    && widthRatio > 0 && widthRatio <= 1 && heightRatio >= 0 && heightRatio <= 1
                    && aspectRatio >= .2f && aspectRatio <= 5f && layer >= 0 && layer < CanvasLimit.MAX);
        }
    }

    record Playback(long position, boolean audible, int volume, float speed,
                    PlaybackRange loop, Long offset, boolean leader) {
        Playback {
            require(position >= 0 && position <= Long.MAX_VALUE / 1000 && volume >= 1 && volume <= 100
                    && speed >= .5f && speed <= 2f);
            require(loop == null || PlaybackRange.master(Long.MAX_VALUE / 1000)
                    .acceptsLoop(loop.start(), loop.end()));
            require(offset == null || (offset >= -MAX_OFFSET && offset <= MAX_OFFSET));
            require(!leader || (offset != null && offset == 0));
        }
    }

    String encode() throws IOException {
        byte[] raw = encodeBinary();
        require(raw.length <= MAX_RAW);

        byte[] dictDeflated = deflate(raw, PRESET_DICT);
        byte[] plainDeflated = deflate(raw, null);

        int compMode = COMP_RAW;
        byte[] bodyBytes = raw;
        if (dictDeflated.length < bodyBytes.length) {
            compMode = COMP_DEFLATE_DICT;
            bodyBytes = dictDeflated;
        }
        if (plainDeflated.length < bodyBytes.length) {
            compMode = COMP_DEFLATE_PLAIN;
            bodyBytes = plainDeflated;
        }

        int envelope = VERSION | (compMode << 3);
        int crc = crc8(envelope, raw);

        byte[] framed = new byte[2 + bodyBytes.length];
        framed[0] = (byte) envelope;
        framed[1] = (byte) crc;
        System.arraycopy(bodyBytes, 0, framed, 2, bodyBytes.length);

        String seed = PREFIX + encodeBase85(framed);
        require(seed.length() <= MAX_TEXT);
        return seed;
    }

    static CanvasSeed decode(String text) throws DataFormatException {
        require(text != null && text.length() <= MAX_TEXT + 4096);
        String trimmed = text.strip();
        require(trimmed.startsWith(PREFIX));
        String body = trimmed.substring(PREFIX.length()).replaceAll("\\s+", "");
        require(!body.isEmpty() && body.length() + PREFIX.length() <= MAX_TEXT);

        byte[] framed = decodeBase85(body);
        require(framed.length >= 3);
        int envelope = framed[0] & 0xFF;
        int version = envelope & 0x07;
        int compMode = (envelope >>> 3) & 0x03;
        require(version == VERSION && compMode <= COMP_DEFLATE_PLAIN && (envelope & ~0x1F) == 0);
        int expectedCrc = framed[1] & 0xFF;

        byte[] raw = switch (compMode) {
            case COMP_RAW -> {
                require(framed.length - 2 <= MAX_RAW);
                yield Arrays.copyOfRange(framed, 2, framed.length);
            }
            case COMP_DEFLATE_DICT -> inflate(framed, 2, framed.length - 2, PRESET_DICT);
            case COMP_DEFLATE_PLAIN -> inflate(framed, 2, framed.length - 2, null);
            default -> throw new IllegalArgumentException("Invalid canvas seed");
        };
        require(crc8(envelope, raw) == expectedCrc);
        return decodeBinary(raw);
    }

    private record GridSpec(int rows, int cols, boolean hasHeight) {}

    private GridSpec detectUniformGrid() {
        int n = windows.size();
        boolean hasHeight = windows.get(0).heightRatio > 0f;
        for (Window w : windows) {
            if ((w.heightRatio > 0f) != hasHeight) return null;
        }
        for (int rows = 1; rows <= 4; rows++) {
            for (int cols = 1; cols <= 4; cols++) {
                if (rows * cols < n) continue;
                boolean matches = true;
                float cellW = 1f / cols;
                float cellH = hasHeight ? 1f / rows : 0f;
                for (int i = 0; i < n; i++) {
                    Window w = windows.get(i);
                    float ex = (i % cols) * cellW;
                    float ey = (i / cols) * (1f / rows);
                    if (Math.abs(w.xRatio - ex) > 0.004f
                            || Math.abs(w.yRatio - ey) > 0.004f
                            || Math.abs(w.widthRatio - cellW) > 0.004f
                            || (hasHeight && Math.abs(w.heightRatio - cellH) > 0.004f)) {
                        matches = false;
                        break;
                    }
                }
                if (matches) return new GridSpec(rows, cols, hasHeight);
            }
        }
        return null;
    }

    private byte[] encodeBinary() {
        boolean hasPlayback = hasPlayback();
        boolean hasGroup = hasGroup();
        boolean customLayers = false;
        for (int i = 0; i < windows.size(); i++) {
            if (windows.get(i).layer != i) {
                customLayers = true;
                break;
            }
        }
        GridSpec grid = detectUniformGrid();

        var hostPool = new StringPool();
        var urlPool = new UrlPool(hostPool);
        var titlePool = new StringPool();
        var uaPool = new StringPool();

        int n = windows.size();
        int[] uriIdx = new int[n];
        int[] pageIdx = new int[n];
        int[] titleIdx = new int[n];
        int[] refMode = new int[n];
        int[] refIdx = new int[n];
        int[] orgMode = new int[n];
        int[] orgIdx = new int[n];
        int[] uaMode = new int[n];
        int[] uaIdx = new int[n];
        int[] mimeCode = new int[n];

        for (int i = 0; i < n; i++) {
            Media m = windows.get(i).source;
            uriIdx[i] = m.uri != null ? urlPool.intern(m.uri) : -1;
            pageIdx[i] = m.pageUrl != null ? urlPool.intern(m.pageUrl) : -1;

            String defTitle = defaultTitle(m.uri != null ? m.uri : m.pageUrl);
            titleIdx[i] = m.title.equals(defTitle) ? -1 : titlePool.intern(m.title);

            mimeCode[i] = encodeMimeCode(m.mimeType);

            String referer = m.headers.get("Referer");
            if (referer == null) {
                refMode[i] = REF_NONE;
            } else if (m.pageUrl != null && referer.equals(m.pageUrl)) {
                refMode[i] = REF_PAGE_URL;
            } else if (m.pageUrl != null && referer.equals(originOf(m.pageUrl) + "/")) {
                refMode[i] = REF_PAGE_ORIGIN_SLASH;
            } else {
                refMode[i] = REF_CUSTOM;
                refIdx[i] = urlPool.intern(referer);
            }

            String origin = m.headers.get("Origin");
            if (origin == null) {
                orgMode[i] = ORG_NONE;
            } else if (m.pageUrl != null && origin.equals(originOf(m.pageUrl))) {
                orgMode[i] = ORG_PAGE;
            } else if (referer != null && origin.equals(originOf(referer))) {
                orgMode[i] = ORG_REFERER;
            } else {
                orgMode[i] = ORG_CUSTOM;
                orgIdx[i] = urlPool.intern(origin);
            }

            String ua = m.headers.get("User-Agent");
            if (ua == null || isDefaultMobileUa(ua)) {
                uaMode[i] = UA_DEFAULT_MOBILE;
            } else if (DESKTOP_UA.equals(ua)) {
                uaMode[i] = UA_DESKTOP;
            } else {
                uaMode[i] = UA_CUSTOM;
                uaIdx[i] = uaPool.intern(ua);
            }
        }

        BinOut out = new BinOut();
        int header = (n - 1)
                | (hasPlayback ? HDR_HAS_PLAYBACK : 0)
                | (hasGroup ? HDR_HAS_GROUP : 0)
                | (customLayers ? HDR_CUSTOM_LAYERS : 0)
                | (grid != null ? HDR_UNIFORM_GRID : 0);
        out.writeByte(header);

        if (grid != null) {
            int gridByte = (grid.rows - 1) | ((grid.cols - 1) << 2) | (grid.hasHeight ? (1 << 4) : 0);
            out.writeByte(gridByte);
        }

        int poolFlags = (titlePool.size() > 0 ? POOL_HAS_TITLES : 0)
                | (uaPool.size() > 0 ? POOL_HAS_UAS : 0);
        out.writeByte(poolFlags);

        // Host pool
        out.writeVarInt(hostPool.size());
        for (String host : hostPool.items) out.writeString(host);

        // URL pool with front-coding for shared host & shared path prefix
        out.writeVarInt(urlPool.size());
        int prevHost = -1;
        String prevRest = "";
        for (int i = 0; i < urlPool.items.size(); i++) {
            UrlEntry u = urlPool.items.get(i);
            boolean sameHost = i > 0 && u.hostIdx == prevHost;
            int sharedPrefix = i > 0 ? commonPrefixChars(prevRest, u.rest) : 0;
            boolean usePrefix = sharedPrefix >= 2;
            int uFlags = (u.https ? URL_HTTPS : 0)
                    | (sameHost ? URL_SAME_HOST : 0)
                    | (usePrefix ? URL_HAS_PREFIX : 0);
            if (usePrefix) {
                int inlineLen = Math.min(sharedPrefix, 31);
                uFlags |= (inlineLen << 3);
            }
            out.writeByte(uFlags);
            if (!sameHost) out.writeVarInt(u.hostIdx);
            if (usePrefix && sharedPrefix >= 31) out.writeVarInt(sharedPrefix);
            out.writeString(usePrefix ? u.rest.substring(sharedPrefix) : u.rest);
            prevHost = u.hostIdx;
            prevRest = u.rest;
        }

        if (titlePool.size() > 0) {
            out.writeVarInt(titlePool.size());
            for (String title : titlePool.items) out.writeString(title);
        }

        if (uaPool.size() > 0) {
            out.writeVarInt(uaPool.size());
            for (String ua : uaPool.items) out.writeString(ua);
        }

        // Write windows
        for (int i = 0; i < n; i++) {
            Window w = windows.get(i);
            Media m = w.source;
            int hFlags = refMode[i] | (orgMode[i] << 2) | (uaMode[i] << 4);
            boolean hasHeaders = hFlags != 0;

            int aspectCode = encodeAspectPreset(w.aspectRatio);
            boolean hasHeight = grid == null && w.heightRatio > 0f;
            boolean customTransform = !w.transform.isDefault();
            boolean hasMatchHint = m.isPageOnly() && m.matchHint != null;
            boolean hasExtra = aspectCode != 0 || hasHeight || customTransform || hasMatchHint;

            int wFlags = (m.isPageOnly() ? WIN_PAGE_ONLY : 0)
                    | (m.pageUrl != null ? WIN_HAS_PAGE_URL : 0)
                    | (titleIdx[i] >= 0 ? WIN_HAS_TITLE : 0)
                    | (hasHeaders ? WIN_HAS_HEADERS : 0)
                    | (hasExtra ? WIN_HAS_EXTRA : 0)
                    | (mimeCode[i] << 5);
            out.writeByte(wFlags);

            if (!m.isPageOnly()) out.writeVarInt(uriIdx[i]);
            if (m.pageUrl != null) out.writeVarInt(pageIdx[i]);
            if (titleIdx[i] >= 0) out.writeVarInt(titleIdx[i]);
            if (mimeCode[i] == 7) out.writeString(m.mimeType);

            if (hasHeaders) {
                out.writeByte(hFlags);
                if (refMode[i] == REF_CUSTOM) out.writeVarInt(refIdx[i]);
                if (orgMode[i] == ORG_CUSTOM) out.writeVarInt(orgIdx[i]);
                if (uaMode[i] == UA_CUSTOM) out.writeVarInt(uaIdx[i]);
            }

            if (customLayers) out.writeByte(w.layer);

            if (grid == null) {
                out.writeByte(quantizeRatio(w.xRatio, false));
                out.writeByte(quantizeRatio(w.yRatio, false));
                out.writeByte(quantizeRatio(w.widthRatio, true));
            }

            if (hasExtra) {
                int extFlags = aspectCode
                        | (hasHeight ? EXT_HAS_HEIGHT : 0)
                        | (customTransform ? EXT_CUSTOM_TRANSFORM : 0)
                        | (hasMatchHint ? EXT_HAS_MATCH_HINT : 0);
                out.writeByte(extFlags);
                if (hasHeight) {
                    out.writeByte(quantizeRatio(w.heightRatio, true));
                }
                if (aspectCode == 7) {
                    int qAspect = Math.max(200, Math.min(5000, Math.round(w.aspectRatio * ASPECT_SCALE)));
                    out.writeU16(qAspect);
                }
                if (customTransform) {
                    int scaleOrd = switch (w.transform.scaleMode()) {
                        case FIT -> 0;
                        case ZOOM -> 1;
                        case FILL -> 2;
                    };
                    int rotOrd = (w.transform.rotationDegrees() / 90) & 0x03;
                    int tByte = scaleOrd | (rotOrd << 2) | (w.transform.mirrored() ? (1 << 4) : 0);
                    out.writeByte(tByte);
                }
                if (hasMatchHint) {
                    out.writeString(m.matchHint);
                }
            }

            if (hasPlayback) {
                Playback p = w.playback;
                int qSpeed = Math.max(0, Math.min(150, Math.round((p.speed - 0.5f) * 100f)));
                int pFlags = (p.audible ? PB_AUDIBLE : 0)
                        | (p.volume != 100 ? PB_CUSTOM_VOLUME : 0)
                        | (qSpeed != 50 ? PB_CUSTOM_SPEED : 0)
                        | (p.position > 0 ? PB_HAS_POSITION : 0)
                        | (p.loop != null ? PB_HAS_LOOP : 0)
                        | (p.offset != null ? PB_IN_GROUP : 0)
                        | (p.leader ? PB_LEADER : 0);
                out.writeByte(pFlags);
                if (p.volume != 100) out.writeByte(p.volume);
                if (qSpeed != 50) out.writeByte(qSpeed);
                if (p.position > 0) out.writeVarLong(p.position);
                if (p.loop != null) {
                    out.writeVarLong(p.loop.start());
                    out.writeVarLong(p.loop.end() - p.loop.start());
                }
                if (p.offset != null && !p.leader) {
                    out.writeSignedVarLong(p.offset);
                }
            }
        }
        return out.toByteArray();
    }

    private static CanvasSeed decodeBinary(byte[] raw) {
        BinIn in = new BinIn(raw);
        int header = in.readByte();
        int count = (header & 0x0F) + 1;
        require(CanvasLimit.valid(count));
        boolean hasPlayback = (header & HDR_HAS_PLAYBACK) != 0;
        boolean hasGroup = (header & HDR_HAS_GROUP) != 0;
        boolean customLayers = (header & HDR_CUSTOM_LAYERS) != 0;
        boolean uniformGrid = (header & HDR_UNIFORM_GRID) != 0;
        require(!hasGroup || hasPlayback);

        GridSpec grid = null;
        if (uniformGrid) {
            int gridByte = in.readByte();
            require((gridByte & ~0x1F) == 0);
            int rows = (gridByte & 0x03) + 1;
            int cols = ((gridByte >>> 2) & 0x03) + 1;
            boolean hasHeight = (gridByte & (1 << 4)) != 0;
            require(rows * cols >= count);
            grid = new GridSpec(rows, cols, hasHeight);
        }

        int poolFlags = in.readByte();
        require((poolFlags & ~0x03) == 0);
        boolean hasTitlePool = (poolFlags & POOL_HAS_TITLES) != 0;
        boolean hasUaPool = (poolFlags & POOL_HAS_UAS) != 0;

        int hostCount = in.readVarInt();
        require(hostCount <= 256);
        List<String> hosts = new ArrayList<>(hostCount);
        for (int i = 0; i < hostCount; i++) hosts.add(in.readString(2048));

        int urlCount = in.readVarInt();
        require(urlCount <= 256);
        List<String> urls = new ArrayList<>(urlCount);
        int prevHost = -1;
        String prevRest = "";
        for (int i = 0; i < urlCount; i++) {
            int uFlags = in.readByte();
            boolean https = (uFlags & URL_HTTPS) != 0;
            boolean sameHost = (uFlags & URL_SAME_HOST) != 0;
            boolean usePrefix = (uFlags & URL_HAS_PREFIX) != 0;
            int hostIdx;
            if (sameHost) {
                require(i > 0 && prevHost >= 0);
                hostIdx = prevHost;
            } else {
                hostIdx = in.readVarInt();
                require(hostIdx < hosts.size());
            }
            String rest;
            if (usePrefix) {
                require(i > 0);
                int prefixLen = (uFlags >>> 3) & 0x1F;
                if (prefixLen == 31) prefixLen = in.readVarInt();
                require(prefixLen <= prevRest.length());
                String suffix = in.readString(16384);
                rest = prevRest.substring(0, prefixLen) + suffix;
                require(rest.length() <= 16384);
            } else {
                require((uFlags & ~0x07) == 0);
                rest = in.readString(16384);
            }
            String fullUrl = (https ? "https://" : "http://") + hosts.get(hostIdx) + rest;
            require(isWebUrl(fullUrl));
            urls.add(fullUrl);
            prevHost = hostIdx;
            prevRest = rest;
        }

        List<String> titles = List.of();
        if (hasTitlePool) {
            int titleCount = in.readVarInt();
            require(titleCount > 0 && titleCount <= 64);
            titles = new ArrayList<>(titleCount);
            for (int i = 0; i < titleCount; i++) titles.add(in.readString(4096));
        }

        List<String> uas = List.of();
        if (hasUaPool) {
            int uaCount = in.readVarInt();
            require(uaCount > 0 && uaCount <= 32);
            uas = new ArrayList<>(uaCount);
            for (int i = 0; i < uaCount; i++) uas.add(in.readString(2048));
        }

        List<Window> windows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int wFlags = in.readByte();
            boolean pageOnly = (wFlags & WIN_PAGE_ONLY) != 0;
            boolean hasPageUrl = (wFlags & WIN_HAS_PAGE_URL) != 0;
            boolean hasTitle = (wFlags & WIN_HAS_TITLE) != 0;
            boolean hasHeaders = (wFlags & WIN_HAS_HEADERS) != 0;
            boolean hasExtra = (wFlags & WIN_HAS_EXTRA) != 0;
            int mimeCode = (wFlags >>> 5) & 0x07;

            String uri = null;
            if (!pageOnly) {
                int idx = in.readVarInt();
                require(idx < urls.size());
                uri = urls.get(idx);
            }
            String pageUrl = null;
            if (hasPageUrl) {
                int idx = in.readVarInt();
                require(idx < urls.size());
                pageUrl = urls.get(idx);
            }
            if (pageOnly) require(pageUrl != null);

            String title = null;
            if (hasTitle) {
                int idx = in.readVarInt();
                require(idx < titles.size());
                title = titles.get(idx);
            }
            String mimeType = mimeCode == 7 ? in.readString(256) : MIME_PRESETS[mimeCode];

            Map<String, String> headers = new LinkedHashMap<>();
            if (hasHeaders) {
                int hFlags = in.readByte();
                require((hFlags & 0xC0) == 0);
                int refMode = hFlags & 0x03;
                int orgMode = (hFlags >>> 2) & 0x03;
                int uaMode = (hFlags >>> 4) & 0x03;
                require(uaMode <= UA_CUSTOM);

                String referer = null;
                switch (refMode) {
                    case REF_NONE -> {}
                    case REF_PAGE_URL -> {
                        require(pageUrl != null);
                        referer = pageUrl;
                    }
                    case REF_PAGE_ORIGIN_SLASH -> {
                        require(pageUrl != null);
                        referer = originOf(pageUrl) + "/";
                    }
                    case REF_CUSTOM -> {
                        int idx = in.readVarInt();
                        require(idx < urls.size());
                        referer = urls.get(idx);
                    }
                    default -> throw new IllegalArgumentException("Invalid canvas seed");
                }
                if (referer != null) headers.put("Referer", referer);

                String origin = null;
                switch (orgMode) {
                    case ORG_NONE -> {}
                    case ORG_PAGE -> {
                        require(pageUrl != null);
                        origin = originOf(pageUrl);
                    }
                    case ORG_REFERER -> {
                        require(referer != null);
                        origin = originOf(referer);
                    }
                    case ORG_CUSTOM -> {
                        int idx = in.readVarInt();
                        require(idx < urls.size());
                        origin = urls.get(idx);
                    }
                    default -> throw new IllegalArgumentException("Invalid canvas seed");
                }
                if (origin != null) headers.put("Origin", origin);

                switch (uaMode) {
                    case UA_DEFAULT_MOBILE -> {}
                    case UA_DESKTOP -> headers.put("User-Agent", DESKTOP_UA);
                    case UA_CUSTOM -> {
                        int idx = in.readVarInt();
                        require(idx < uas.size());
                        headers.put("User-Agent", uas.get(idx));
                    }
                    default -> throw new IllegalArgumentException("Invalid canvas seed");
                }
            }

            int layer = customLayers ? in.readByte() : i;

            float xRatio, yRatio, widthRatio, heightRatio;
            if (grid != null) {
                widthRatio = 1f / grid.cols;
                xRatio = (i % grid.cols) * widthRatio;
                yRatio = (i / grid.cols) * (1f / grid.rows);
                heightRatio = grid.hasHeight ? (1f / grid.rows) : 0f;
            } else {
                xRatio = decodeRatio(in.readByte());
                yRatio = decodeRatio(in.readByte());
                widthRatio = decodeRatio(in.readByte());
                heightRatio = 0f;
            }

            float aspectRatio = ASPECT_PRESETS[0]; // default 16:9
            VideoTransform transform = VideoTransform.DEFAULT;
            String matchHint = null;
            if (hasExtra) {
                int extFlags = in.readByte();
                require((extFlags & ~0x3F) == 0);
                int aspectCode = extFlags & 0x07;
                boolean hasHeight = (extFlags & EXT_HAS_HEIGHT) != 0;
                boolean customTransform = (extFlags & EXT_CUSTOM_TRANSFORM) != 0;
                boolean hasMatchHint = (extFlags & EXT_HAS_MATCH_HINT) != 0;
                require(!hasHeight || grid == null);
                require(!hasMatchHint || pageOnly);

                if (hasHeight) {
                    heightRatio = decodeRatio(in.readByte());
                }
                if (aspectCode < ASPECT_PRESETS.length) {
                    aspectRatio = ASPECT_PRESETS[aspectCode];
                } else {
                    int qAspect = in.readU16();
                    require(qAspect >= 200 && qAspect <= 5000);
                    aspectRatio = qAspect / (float) ASPECT_SCALE;
                }
                if (customTransform) {
                    int tByte = in.readByte();
                    require((tByte & ~0x1F) == 0);
                    int scaleOrd = tByte & 0x03;
                    require(scaleOrd <= 2);
                    VideoTransform.ScaleMode scaleMode = switch (scaleOrd) {
                        case 0 -> VideoTransform.ScaleMode.FIT;
                        case 1 -> VideoTransform.ScaleMode.ZOOM;
                        default -> VideoTransform.ScaleMode.FILL;
                    };
                    int rot = ((tByte >>> 2) & 0x03) * 90;
                    boolean mirrored = (tByte & (1 << 4)) != 0;
                    transform = new VideoTransform(scaleMode, rot, mirrored);
                }
                if (hasMatchHint) {
                    matchHint = in.readString(64);
                }
            }

            Playback playback = null;
            if (hasPlayback) {
                int pFlags = in.readByte();
                require((pFlags & 0x80) == 0);
                boolean audible = (pFlags & PB_AUDIBLE) != 0;
                int volume = (pFlags & PB_CUSTOM_VOLUME) != 0 ? in.readByte() : 100;
                float speed;
                if ((pFlags & PB_CUSTOM_SPEED) != 0) {
                    int qSpeed = in.readByte();
                    require(qSpeed <= 150);
                    speed = (50 + qSpeed) / 100f;
                } else {
                    speed = 1f;
                }
                long position = (pFlags & PB_HAS_POSITION) != 0 ? in.readVarLong() : 0L;
                PlaybackRange loop = null;
                if ((pFlags & PB_HAS_LOOP) != 0) {
                    long start = in.readVarLong();
                    long delta = in.readVarLong();
                    require(delta >= 0 && start <= Long.MAX_VALUE - delta);
                    loop = new PlaybackRange(start, start + delta);
                }
                boolean inGroup = (pFlags & PB_IN_GROUP) != 0;
                boolean leader = (pFlags & PB_LEADER) != 0;
                require(!inGroup || hasGroup);
                require(!leader || inGroup);
                Long offset = null;
                if (inGroup) {
                    offset = leader ? 0L : in.readSignedVarLong();
                }
                playback = new Playback(position, audible, volume, speed, loop, offset, leader);
            }

            Media media = new Media(uri, title, mimeType, pageUrl, matchHint, headers);
            windows.add(new Window(media, xRatio, yRatio, widthRatio, heightRatio,
                    aspectRatio, layer, transform, playback));
        }

        require(in.remaining() == 0);
        CanvasSeed seed = new CanvasSeed(windows);
        require(seed.hasGroup() == hasGroup);
        return seed;
    }

    static boolean isWebUrl(String value) {
        if (value == null || value.length() > 16384 || !singleLine(value)) return false;
        try {
            URI uri = URI.create(value);
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getPort() <= 65535;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static boolean isDefaultMobileUa(String ua) {
        if (ua == null || ua.isBlank()) return true;
        if (DEFAULT_MOBILE_UA.equals(ua)) return true;
        return ua.startsWith("Mozilla/5.0 (Linux; Android ")
                && ua.contains("AppleWebKit/537.36")
                && ua.contains("Mobile Safari/537.36");
    }

    static String defaultTitle(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "视频";
        try {
            URI uri = URI.create(rawUrl);
            String path = uri.getPath();
            if (path != null && !path.isBlank()) {
                String[] parts = path.split("/");
                for (int i = parts.length - 1; i >= 0; i--) {
                    if (!parts[i].isBlank()) return parts[i].trim();
                }
            }
            String host = uri.getHost();
            if (host != null && !host.isBlank()) return host;
        } catch (IllegalArgumentException ignored) {
        }
        return "视频";
    }

    private static int commonPrefixChars(String a, String b) {
        int limit = Math.min(a.length(), b.length());
        int i = 0;
        while (i < limit && a.charAt(i) == b.charAt(i)) i++;
        // Never split a UTF-16 surrogate pair
        if (i > 0 && Character.isHighSurrogate(a.charAt(i - 1))) i--;
        return i;
    }

    private static String originOf(String rawUrl) {
        URI uri = URI.create(rawUrl);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String authority = uri.getRawAuthority();
        return scheme + "://" + authority;
    }

    private static int encodeMimeCode(String mimeType) {
        if (mimeType == null) return 0;
        for (int i = 1; i < MIME_PRESETS.length; i++) {
            if (MIME_PRESETS[i].equalsIgnoreCase(mimeType)) return i;
        }
        return 7;
    }

    private static int encodeAspectPreset(float aspect) {
        for (int i = 0; i < ASPECT_PRESETS.length; i++) {
            if (Math.abs(aspect - ASPECT_PRESETS[i]) < 0.0005f) return i;
        }
        return 7;
    }

    private static int quantizeRatio(float value, boolean positive) {
        int q = Math.round(value * RATIO_SCALE);
        int min = positive ? 1 : 0;
        return Math.max(min, Math.min(RATIO_SCALE, q));
    }

    private static float decodeRatio(int q) {
        require(q <= RATIO_SCALE);
        return q / (float) RATIO_SCALE;
    }

    private static byte[] deflate(byte[] input, byte[] dict) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            if (dict != null) deflater.setDictionary(dict);
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(input.length);
            byte[] buf = new byte[1024];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count == 0 && deflater.needsInput()) break;
                out.write(buf, 0, count);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] inflate(byte[] data, int offset, int length, byte[] dict) throws DataFormatException {
        Inflater inflater = new Inflater(true);
        byte[] out = new byte[MAX_RAW + 1];
        try {
            if (dict != null) inflater.setDictionary(dict);
            inflater.setInput(data, offset, length);
            int total = 0;
            while (!inflater.finished()) {
                int n = inflater.inflate(out, total, out.length - total);
                total += n;
                if (total > MAX_RAW) {
                    throw new IllegalArgumentException("Invalid canvas seed");
                }
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IllegalArgumentException("Invalid canvas seed");
                    }
                    break;
                }
            }
            require(inflater.finished() && inflater.getRemaining() == 0);
            return Arrays.copyOf(out, total);
        } finally {
            inflater.end();
        }
    }

    private static int crc8(int envelope, byte[] data) {
        int crc = 0xFF ^ (envelope & 0xFF);
        for (int bit = 0; bit < 8; bit++) {
            crc = (crc & 0x80) != 0 ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
        }
        for (byte b : data) {
            crc ^= (b & 0xFF);
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80) != 0 ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
            }
        }
        return crc;
    }

    static String encodeBase85(byte[] data) {
        int full = data.length / 4;
        int rem = data.length % 4;
        StringBuilder sb = new StringBuilder(full * 5 + (rem == 0 ? 0 : rem + 1));
        char[] digits = new char[5];
        for (int i = 0; i < full; i++) {
            int off = i * 4;
            long v = ((data[off] & 0xFFL) << 24)
                    | ((data[off + 1] & 0xFFL) << 16)
                    | ((data[off + 2] & 0xFFL) << 8)
                    | (data[off + 3] & 0xFFL);
            for (int d = 4; d >= 0; d--) {
                digits[d] = BASE85_ALPHABET.charAt((int) (v % 85));
                v /= 85;
            }
            sb.append(digits, 0, 5);
        }
        if (rem > 0) {
            long v = 0;
            int off = full * 4;
            for (int j = 0; j < rem; j++) {
                v = (v << 8) | (data[off + j] & 0xFFL);
            }
            int outChars = rem + 1;
            for (int d = outChars - 1; d >= 0; d--) {
                digits[d] = BASE85_ALPHABET.charAt((int) (v % 85));
                v /= 85;
            }
            sb.append(digits, 0, outChars);
        }
        return sb.toString();
    }

    static byte[] decodeBase85(String text) {
        int len = text.length();
        int full = len / 5;
        int rem = len % 5;
        require(rem != 1);
        byte[] out = new byte[full * 4 + (rem == 0 ? 0 : rem - 1)];
        int outPos = 0;
        for (int i = 0; i < full; i++) {
            long v = 0;
            int off = i * 5;
            for (int j = 0; j < 5; j++) {
                int digit = base85Digit(text.charAt(off + j));
                v = v * 85 + digit;
            }
            require(v <= 0xFFFF_FFFFL);
            out[outPos++] = (byte) ((v >>> 24) & 0xFF);
            out[outPos++] = (byte) ((v >>> 16) & 0xFF);
            out[outPos++] = (byte) ((v >>> 8) & 0xFF);
            out[outPos++] = (byte) (v & 0xFF);
        }
        if (rem > 0) {
            long v = 0;
            int off = full * 5;
            for (int j = 0; j < rem; j++) {
                int digit = base85Digit(text.charAt(off + j));
                v = v * 85 + digit;
            }
            int bytes = rem - 1;
            require(v < (1L << (8 * bytes)));
            for (int shift = (bytes - 1) * 8; shift >= 0; shift -= 8) {
                out[outPos++] = (byte) ((v >>> shift) & 0xFF);
            }
        }
        return out;
    }

    private static int base85Digit(char c) {
        require(c < 128);
        int digit = BASE85_DECODE[c];
        require(digit >= 0);
        return digit;
    }

    private static boolean singleLine(String value) {
        return value.chars().noneMatch(Character::isISOControl);
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid canvas seed");
    }

    private static final class StringPool {
        final List<String> items = new ArrayList<>();
        private final Map<String, Integer> index = new LinkedHashMap<>();

        int intern(String s) {
            Integer existing = index.get(s);
            if (existing != null) return existing;
            int id = items.size();
            items.add(s);
            index.put(s, id);
            return id;
        }

        int size() {
            return items.size();
        }
    }

    private record UrlEntry(boolean https, int hostIdx, String rest) {}

    private static final class UrlPool {
        final List<UrlEntry> items = new ArrayList<>();
        private final Map<String, Integer> index = new LinkedHashMap<>();
        private final StringPool hostPool;

        UrlPool(StringPool hostPool) {
            this.hostPool = hostPool;
        }

        int intern(String rawUrl) {
            Integer existing = index.get(rawUrl);
            if (existing != null) return existing;
            int schemeEnd = rawUrl.indexOf("://");
            require(schemeEnd > 0);
            boolean https = "https".equalsIgnoreCase(rawUrl.substring(0, schemeEnd));
            int authStart = schemeEnd + 3;
            int authEnd = rawUrl.length();
            for (int i = authStart; i < rawUrl.length(); i++) {
                char c = rawUrl.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    authEnd = i;
                    break;
                }
            }
            String authority = rawUrl.substring(authStart, authEnd);
            String rest = rawUrl.substring(authEnd);
            int hostIdx = hostPool.intern(authority);
            int id = items.size();
            items.add(new UrlEntry(https, hostIdx, rest));
            index.put(rawUrl, id);
            return id;
        }

        int size() {
            return items.size();
        }
    }

    private static final class BinOut {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);

        void writeByte(int v) {
            buf.write(v & 0xFF);
        }

        void writeU16(int v) {
            buf.write((v >>> 8) & 0xFF);
            buf.write(v & 0xFF);
        }

        void writeVarInt(int v) {
            writeVarLong(v & 0xFFFF_FFFFL);
        }

        void writeVarLong(long v) {
            while ((v & ~0x7FL) != 0) {
                buf.write((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
            buf.write((int) v);
        }

        void writeSignedVarLong(long v) {
            long zigzag = (v << 1) ^ (v >> 63);
            writeVarLong(zigzag);
        }

        void writeString(String s) {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            writeVarInt(bytes.length);
            buf.write(bytes, 0, bytes.length);
        }

        byte[] toByteArray() {
            return buf.toByteArray();
        }
    }

    private static final class BinIn {
        private final byte[] data;
        private int pos;

        BinIn(byte[] data) {
            this.data = data;
        }

        int remaining() {
            return data.length - pos;
        }

        int readByte() {
            require(pos < data.length);
            return data[pos++] & 0xFF;
        }

        int readU16() {
            require(pos + 2 <= data.length);
            int hi = data[pos++] & 0xFF;
            int lo = data[pos++] & 0xFF;
            return (hi << 8) | lo;
        }

        int readVarInt() {
            long v = readVarLong();
            require(v >= 0 && v <= Integer.MAX_VALUE);
            return (int) v;
        }

        long readVarLong() {
            long result = 0;
            int shift = 0;
            while (true) {
                require(shift < 64);
                int b = readByte();
                if (shift == 63) require((b & 0xFE) == 0);
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
                shift += 7;
            }
        }

        long readSignedVarLong() {
            long z = readVarLong();
            return (z >>> 1) ^ -(z & 1L);
        }

        String readString(int maxChars) {
            int len = readVarInt();
            require(len <= remaining() && len <= maxChars * 4);
            String s = new String(data, pos, len, StandardCharsets.UTF_8);
            pos += len;
            require(s.length() <= maxChars);
            return s;
        }
    }
}
