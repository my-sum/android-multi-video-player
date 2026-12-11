package com.local.multivideo;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ShareQueueActivity extends Activity {
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"'\\u4e00-\\u9fff]+",
            Pattern.CASE_INSENSITIVE);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handleIncomingIntent(getIntent());
        finish();
        overridePendingTransition(0, 0);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        PlaylistStore store = PlaylistStore.get(this);

        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            List<Uri> uris = extractSharedUris(intent);
            addLocalUris(store, uris);
            return;
        }

        if (Intent.ACTION_VIEW.equals(action)) {
            Uri data = intent.getData();
            if (data == null) {
                toast(R.string.share_invalid_link);
                return;
            }
            if (VideoSniffer.isHttpUrl(data)) {
                handleSharedHttpUrl(store, data.toString(), extractIntentTitle(intent, null),
                        extractIntentHeaders(intent), intent.getType());
            } else {
                List<Uri> single = new ArrayList<>(1);
                single.add(data);
                addLocalUris(store, single);
            }
            return;
        }

        if (Intent.ACTION_SEND.equals(action)) {
            Uri streamUri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (streamUri != null) {
                if (VideoSniffer.isHttpUrl(streamUri)) {
                    handleSharedHttpUrl(store, streamUri.toString(), extractIntentTitle(intent, null),
                            extractIntentHeaders(intent), intent.getType());
                } else {
                    List<Uri> single = new ArrayList<>(1);
                    single.add(streamUri);
                    addLocalUris(store, single);
                }
                return;
            }

            CharSequence rawText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (rawText == null) {
                rawText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            }
            if (rawText == null || rawText.toString().isBlank()) {
                toast(R.string.share_invalid_link);
                return;
            }
            String text = rawText.toString().trim();
            String url = extractFirstUrl(text);
            if (url == null) {
                toast(R.string.share_invalid_link);
                return;
            }
            String fallbackTitle = extractTitleFromSharedText(text, url);
            String title = extractIntentTitle(intent, fallbackTitle);
            handleSharedHttpUrl(store, url, title, extractIntentHeaders(intent), intent.getType());
        }
    }

    private void handleSharedHttpUrl(PlaylistStore store, String url, String title,
                                     Map<String, String> headers, String intentMime) {
        Uri uri = Uri.parse(url);
        String detectedMime = VideoSniffer.detectMimeFromUrl(uri);
        boolean explicitlyVideoMime = intentMime != null
                && (intentMime.toLowerCase(Locale.ROOT).startsWith("video/")
                || intentMime.toLowerCase(Locale.ROOT).contains("mpegurl")
                || intentMime.toLowerCase(Locale.ROOT).contains("dash+xml"));

        if (detectedMime != null || explicitlyVideoMime) {
            String mime = detectedMime != null ? detectedMime : intentMime;
            VideoSource source = VideoSource.web(url, title, mime, headers, headers.get("Referer"), null);
            boolean added = store.add(source, true);
            if (added) {
                toast(R.string.share_added_fast, store.size());
            } else {
                toast(R.string.share_already_exists);
            }
            return;
        }

        // Regular webpage URL (e.g. Chrome Share): enqueue silent background sniffing without switching apps.
        BackgroundSniffService.enqueue(this, url, title, headers);
        toast(R.string.share_sniffing_background);
    }

    private void addLocalUris(PlaylistStore store, List<Uri> uris) {
        if (uris.isEmpty()) {
            toast(R.string.share_invalid_link);
            return;
        }
        List<VideoSource> sources = new ArrayList<>(uris.size());
        for (Uri uri : uris) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
            }
            sources.add(VideoSource.local(uri, queryDisplayName(uri)));
        }
        List<VideoSource> added = store.addAll(sources, true);
        if (!added.isEmpty()) {
            toast(R.string.share_added_fast, store.size());
        } else {
            toast(R.string.share_already_exists);
        }
    }

    private List<Uri> extractSharedUris(Intent intent) {
        LinkedHashSet<Uri> set = new LinkedHashSet<>();
        ArrayList<Uri> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
        if (streams != null) {
            for (Uri uri : streams) {
                if (uri != null) {
                    set.add(uri);
                }
            }
        }
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) {
                    set.add(uri);
                }
            }
        }
        return new ArrayList<>(set);
    }

    private String extractIntentTitle(Intent intent, String fallback) {
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (subject != null && !subject.isBlank()) {
            return subject.trim();
        }
        String extraTitle = intent.getStringExtra("title");
        if (extraTitle != null && !extraTitle.isBlank()) {
            return extraTitle.trim();
        }
        return fallback;
    }

    private Map<String, String> extractIntentHeaders(Intent intent) {
        Map<String, String> headers = new LinkedHashMap<>();
        // Standard MX Player / Via / X-Browser convention: alternating [key, value, key, value]
        String[] pairs = intent.getStringArrayExtra("headers");
        if (pairs != null) {
            for (int i = 0; i + 1 < pairs.length; i += 2) {
                if (pairs[i] != null && !pairs[i].isBlank() && pairs[i + 1] != null && !pairs[i + 1].isBlank()) {
                    headers.put(pairs[i].trim(), pairs[i + 1].trim());
                }
            }
        }
        Bundle headerBundle = intent.getBundleExtra("headers");
        if (headerBundle != null) {
            for (String key : headerBundle.keySet()) {
                String value = headerBundle.getString(key);
                if (value != null && !value.isBlank()) {
                    headers.put(key, value);
                }
            }
        }
        String referer = intent.getStringExtra("referer");
        if (referer == null) {
            referer = intent.getStringExtra("Referer");
        }
        if (referer != null && !referer.isBlank() && !headers.containsKey("Referer")) {
            headers.put("Referer", referer.trim());
        }
        String ua = intent.getStringExtra("user_agent");
        if (ua == null) {
            ua = intent.getStringExtra("User-Agent");
        }
        if (ua != null && !ua.isBlank() && !headers.containsKey("User-Agent")) {
            headers.put("User-Agent", ua.trim());
        }
        String cookie = intent.getStringExtra("cookie");
        if (cookie == null) {
            cookie = intent.getStringExtra("Cookie");
        }
        if (cookie != null && !cookie.isBlank() && !headers.containsKey("Cookie")) {
            headers.put("Cookie", cookie.trim());
        }
        return headers;
    }

    static String extractFirstUrl(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = URL_PATTERN.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        String url = matcher.group();
        while (url.endsWith(".") || url.endsWith(",") || url.endsWith(")") || url.endsWith("]")
                || url.endsWith("。") || url.endsWith("，") || url.endsWith("；") || url.endsWith(";")) {
            url = url.substring(0, url.length() - 1);
        }
        return url.isBlank() ? null : url;
    }

    static String extractTitleFromSharedText(String fullText, String url) {
        String remainder = fullText.replace(url, "").trim();
        remainder = remainder.replaceAll("[\\r\\n]+", " ").trim();
        if (remainder.length() > 80) {
            remainder = remainder.substring(0, 80).trim();
        }
        return remainder.isBlank() ? null : remainder;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
        }
        String last = uri.getLastPathSegment();
        return (last != null && !last.isBlank()) ? last : getString(R.string.unknown_video);
    }

    private void toast(int resId, Object... args) {
        Toast.makeText(getApplicationContext(), getString(resId, args), Toast.LENGTH_SHORT).show();
    }
}
