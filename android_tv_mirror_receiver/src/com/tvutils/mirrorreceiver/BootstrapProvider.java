package com.tvutils.mirrorreceiver;

import android.Manifest;
import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;

import java.util.ArrayList;

/** Stock shell call only. No storage, URI grants, UI launch, or background listener. */
public final class BootstrapProvider extends ContentProvider {
    private static final String AUTHORITY = "com.tvutils.mirrorreceiver.bootstrap";

    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String authority, String method, String arg, Bundle extras) {
        // ContentProvider.call does not enforce operation-specific permissions. Do not trust
        // a package/attribution string, a permission delegated to an app, or even UID 0.
        if (Binder.getCallingUid() != Process.SHELL_UID) throw new SecurityException("ADB shell required");
        Context context = getContext();
        if (context == null) return Bundle.EMPTY;
        context.enforceCallingPermission(Manifest.permission.DUMP, "ADB shell permission required");
        if (!Process.myUserHandle().equals(UserHandle.getUserHandleForUid(Process.SHELL_UID))
                || !AUTHORITY.equals(authority) || !"prepare".equals(method) || arg != null
                || (extras != null && !extras.isEmpty())) return Bundle.EMPTY;

        // After authentication, inspect the receiver's own active network, not the caller's.
        long identity = Binder.clearCallingIdentity();
        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            LanInterface lan = cm == null ? null : LanInterface.current(cm);
            return lan == null ? Bundle.EMPTY : ReceiverInvites.prepare(lan);
        } catch (RuntimeException unavailable) {
            return Bundle.EMPTY;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sortOrder) {
        throw new UnsupportedOperationException();
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override public int bulkInsert(Uri uri, ContentValues[] values) {
        throw new UnsupportedOperationException();
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }

    @Override public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> operations) {
        throw new UnsupportedOperationException();
    }
}
