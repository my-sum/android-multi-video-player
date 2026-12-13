package com.local.multivideo.discovery;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Local SQLite store for lightweight implicit interest learning.
 *
 * <p>Tracks per-seed (and dampened global) term weights updated when the user plays,
 * promotes to manual playlist, or dismisses automatically discovered videos.
 * Weights stay bounded and inspectable so learning remains transparent and resettable.
 */
public final class InterestProfileStore extends SQLiteOpenHelper {
    public enum FeedbackType {
        PLAYED(0.5),
        PROMOTED_TO_PLAYLIST(1.5),
        DISMISSED(-1.5);

        public final double delta;

        FeedbackType(double delta) {
            this.delta = delta;
        }
    }

    public static final class LearnedTerm {
        public final String term;
        public final double weight;
        public final int hitCount;

        public LearnedTerm(String term, double weight, int hitCount) {
            this.term = term;
            this.weight = weight;
            this.hitCount = hitCount;
        }
    }

    private static final String DB_NAME = "discovery_interest.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE = "term_weights";
    private static final String GLOBAL_SCOPE = "*";

    private static final double MIN_WEIGHT = -5.0;
    private static final double MAX_WEIGHT = 6.0;
    private static final double GLOBAL_DAMPENING = 0.35;
    private static final int MAX_TERMS_PER_SCOPE = 250;

    private static volatile InterestProfileStore instance;

    public static InterestProfileStore get(Context context) {
        if (instance == null) {
            synchronized (InterestProfileStore.class) {
                if (instance == null) {
                    instance = new InterestProfileStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private InterestProfileStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.enableWriteAheadLogging();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "scope TEXT NOT NULL, "
                + "term TEXT NOT NULL, "
                + "weight REAL NOT NULL, "
                + "hit_count INTEGER NOT NULL, "
                + "updated_at INTEGER NOT NULL, "
                + "PRIMARY KEY (scope, term))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_interest_scope_weight ON " + TABLE
                + " (scope, weight DESC, updated_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_interest_scope_updated ON " + TABLE
                + " (scope, updated_at DESC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        onCreate(db);
    }

    /**
     * Records implicit feedback from a discovered video's title and category context.
     */
    public synchronized void recordFeedback(String seedId, String title, String categoryContext,
                                            FeedbackType feedbackType) {
        if (feedbackType == null) {
            return;
        }
        String combined = ((title == null ? "" : title) + " " + (categoryContext == null ? "" : categoryContext)).trim();
        Set<String> terms = InterestMatcher.extractTerms(combined);
        if (terms.isEmpty()) {
            return;
        }

        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (seedId != null && !seedId.isBlank()) {
                applyTermsToScope(db, seedId.trim(), terms, feedbackType.delta, now);
                trimScopeIfNeeded(db, seedId.trim());
            }
            applyTermsToScope(db, GLOBAL_SCOPE, terms, feedbackType.delta * 0.5, now);
            trimScopeIfNeeded(db, GLOBAL_SCOPE);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /**
     * Loads merged implicit weights for scoring links under a specific seed.
     * Seed-specific learned terms take full strength; global learned terms contribute gently.
     */
    public synchronized Map<String, Double> getWeightsForSeed(String seedId) {
        Map<String, Double> merged = new LinkedHashMap<>();
        SQLiteDatabase db = getReadableDatabase();

        loadScopeInto(db, GLOBAL_SCOPE, GLOBAL_DAMPENING, merged);
        if (seedId != null && !seedId.isBlank()) {
            loadScopeInto(db, seedId.trim(), 1.0, merged);
        }
        return Collections.unmodifiableMap(merged);
    }

    /**
     * Returns the strongest learned terms for UI inspection / debugging.
     */
    public synchronized List<LearnedTerm> getTopLearnedTerms(String seedId, int limit) {
        String scope = (seedId == null || seedId.isBlank()) ? GLOBAL_SCOPE : seedId.trim();
        int safeLimit = Math.max(1, limit);
        List<LearnedTerm> result = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(
                TABLE,
                new String[]{"term", "weight", "hit_count"},
                "scope = ?",
                new String[]{scope},
                null,
                null,
                "ABS(weight) DESC, updated_at DESC",
                String.valueOf(safeLimit))) {
            while (c.moveToNext()) {
                result.add(new LearnedTerm(c.getString(0), c.getDouble(1), c.getInt(2)));
            }
        }
        return result;
    }

    public synchronized void clearForSeed(String seedId) {
        if (seedId == null || seedId.isBlank()) {
            return;
        }
        getWritableDatabase().delete(TABLE, "scope = ?", new String[]{seedId.trim()});
    }

    public synchronized void clearAll() {
        getWritableDatabase().delete(TABLE, null, null);
    }

    private void applyTermsToScope(SQLiteDatabase db, String scope, Set<String> terms,
                                   double delta, long now) {
        for (String term : terms) {
            double currentWeight = 0.0;
            int hitCount = 0;
            try (Cursor c = db.query(
                    TABLE,
                    new String[]{"weight", "hit_count"},
                    "scope = ? AND term = ?",
                    new String[]{scope, term},
                    null, null, null, "1")) {
                if (c.moveToFirst()) {
                    currentWeight = c.getDouble(0);
                    hitCount = c.getInt(1);
                }
            }
            double nextWeight = clamp(currentWeight + delta, MIN_WEIGHT, MAX_WEIGHT);
            ContentValues values = new ContentValues();
            values.put("scope", scope);
            values.put("term", term);
            values.put("weight", nextWeight);
            values.put("hit_count", hitCount + 1);
            values.put("updated_at", now);
            db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    private void loadScopeInto(SQLiteDatabase db, String scope, double multiplier, Map<String, Double> target) {
        try (Cursor c = db.query(
                TABLE,
                new String[]{"term", "weight"},
                "scope = ?",
                new String[]{scope},
                null, null, null)) {
            while (c.moveToNext()) {
                String term = c.getString(0);
                double weight = c.getDouble(1) * multiplier;
                Double existing = target.get(term);
                double combined = clamp((existing == null ? 0.0 : existing) + weight, MIN_WEIGHT, MAX_WEIGHT);
                target.put(term, combined);
            }
        }
    }

    private void trimScopeIfNeeded(SQLiteDatabase db, String scope) {
        db.execSQL("DELETE FROM " + TABLE + " WHERE scope = ? AND term NOT IN ("
                + "SELECT term FROM " + TABLE
                + " WHERE scope = ? ORDER BY ABS(weight) DESC, updated_at DESC LIMIT " + MAX_TERMS_PER_SCOPE + ")",
                new Object[]{scope, scope});
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
