package com.airplay.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/** Only the companion launcher signed by the same publisher can query or restart us. */
public final class ReceiverControl extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        getContext().enforceCallingPermission("com.airplay.android.CONTROL", "Receiver control");
        if (!"com.omeda.arc".equals(getCallingPackage())) throw new SecurityException();
        android.content.SharedPreferences prefs = getContext().getSharedPreferences("power", 0);
        if ("toggleStandby".equals(method)) {
            synchronized (ReceiverControl.class) {
                prefs.edit().putBoolean("standby", !prefs.getBoolean("standby", true)).apply();
            }
        } else if ("restart".equals(method)) AirPlayService.restart(getContext());
        else if (!"status".equals(method)) throw new IllegalArgumentException();
        Bundle result = new Bundle();
        result.putBoolean("standby", prefs.getBoolean("standby", true));
        result.putString("state", AirPlayService.state().name());
        result.putString("reason", AirPlayService.lastReason);
        return result;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
