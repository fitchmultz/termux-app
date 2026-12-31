package com.termux.api.apis;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.robolectric.Robolectric;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

public final class QueryProvider extends ContentProvider {
    record RecordedQuery(Uri uri, String selection, String[] selectionArgs, String sortOrder) {}

    final List<RecordedQuery> queries = new ArrayList<>();
    Function<RecordedQuery, Cursor> responder = q -> null;

    static QueryProvider install(String authority) {
        return Robolectric.buildContentProvider(QueryProvider.class).create(authority).get();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
            @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        RecordedQuery q = new RecordedQuery(uri, selection, selectionArgs, sortOrder);
        queries.add(q);
        return responder.apply(q);
    }

    @Nullable @Override public String getType(@NonNull Uri uri) { return null; }
    @Nullable @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) { return null; }
    @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
    @Override public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
}
