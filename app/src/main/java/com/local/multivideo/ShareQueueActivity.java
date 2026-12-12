package com.local.multivideo;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.widget.Toast;

import com.local.multivideo.core.VideoSource;
import com.local.multivideo.player.PlaylistStore;
import com.local.multivideo.sniffer.BackgroundSniffService;
import com.local.multivideo.sniffer.VideoSniffer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class ShareQueueActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null && savedInstanceState.getBoolean("picking")) {
            picking = true;
            return;
        }
        handleIncomingIntent(getIntent());
        if (waiting) return;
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
            String url = VideoSniffer.extractFirstUrl(text);
            if (url == null) {
                toast(R.string.share_invalid_link);
                return;
            }
            String fallbackTitle = VideoSniffer.extractTitleFromSharedText(text, url);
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

    private boolean waiting;
    private boolean picking;
    private static final int GRANT_READ = 161;

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("picking", picking);
    }

    private void requestPermanentAccess(int missing) {
        waiting = true;
        new android.app.AlertDialog.Builder(this)
                .setMessage(getString(R.string.share_temporary, missing))
                .setPositiveButton(R.string.choose_videos, (d, w) -> {
                    picking = true;
                    try {
                        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .addCategory(Intent.CATEGORY_OPENABLE).setType("video/*")
                                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), GRANT_READ);
                    } catch (android.content.ActivityNotFoundException e) {
                        toast(R.string.picker_missing);
                        finish();
                    }
                }).setNegativeButton(R.string.cancel, (d, w) -> finish())
                .setOnCancelListener(d -> finish()).show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == GRANT_READ && result == RESULT_OK && data != null) {
            List<Uri> uris = extractSharedUris(data);
            if (data.getData() != null && !uris.contains(data.getData())) uris.add(data.getData());
            addLocalUris(PlaylistStore.get(this), uris);
        }
        finish();
    }

    private void addLocalUris(PlaylistStore store, List<Uri> uris) {
        if (uris.isEmpty()) {
            toast(R.string.share_invalid_link);
            return;
        }
        int missing = 0;
        List<VideoSource> sources = new ArrayList<>(uris.size());
        for (Uri uri : uris) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                sources.add(VideoSource.local(uri, queryDisplayName(uri)));
            } catch (SecurityException | IllegalArgumentException error) {
                missing++;
            }
        }
        if (missing > 0) {
            if (picking) toast(R.string.share_permission_failed, missing);
            else requestPermanentAccess(missing);
        }
        if (sources.isEmpty()) return;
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
