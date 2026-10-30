/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package com.android.server.oplus;

import android.content.Context;
import android.hardware.power.Boost;
import android.hardware.power.Mode;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.PowerManagerInternal;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.LongSparseArray;
import android.util.Slog;

import com.android.internal.util.DumpUtils;
import com.android.server.LocalServices;
import com.android.server.SystemService;

import java.io.FileDescriptor;
import java.io.PrintWriter;

/**
 * Camera-only compatibility for the native part of ColorOS' osensemanager protocol.
 *
 * <p>The stock service cannot be started with the AOSP framework: it requires the
 * full OPlus framework and its system-server extensions. The camera provider
 * sends native resource requests to the same Binder name, so translate only
 * those requests into standard Android camera power hints. Other OSense calls
 * remain unsupported rather than reporting a false success.
 */
public final class OplusCameraOsenseService extends SystemService {
    private static final String TAG = "OplusCameraOsense";
    private static final String SERVICE_NAME = "osensemanager";
    private static final String DESCRIPTOR = "com.oplus.osense.IOsenseResManager";

    // Native transaction numbers from the ColorOS OsenseResManagerService.
    private static final int TRANSACTION_CHECK_PERMISSION = 10001;
    private static final int TRANSACTION_READ_FILE = 10007;
    private static final int TRANSACTION_IS_UAF_ENABLED = 10014;
    private static final int TRANSACTION_REQUEST_RESOURCE = 10011;
    private static final int TRANSACTION_RELEASE_RESOURCE = 10012;

    private static final int STREAM_THRESHOLD_MS = 30_000;
    private static final int MAX_STREAM_MS = 10 * 60_000;
    private static final int MAX_BOOST_MS = 5_000;

    private final Object mLock = new Object();
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final LongSparseArray<Runnable> mStreamTimeouts = new LongSparseArray<>();
    private int mRequestCount;
    private int mReleaseCount;
    private int mLastEventId;
    private int mLastDurationMs;

    private final IBinder mBinder = new Binder() {
        {
            attachInterface(null, DESCRIPTOR);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == TRANSACTION_READ_FILE) {
                // Stock returns an empty string; Camera uses this probe while starting.
                reply.writeString("");
                return true;
            }
            if (code == TRANSACTION_IS_UAF_ENABLED) {
                data.enforceInterface(DESCRIPTOR);
                // No user-aware framework is running in this compatibility service.
                reply.writeBoolean(false);
                return true;
            }
            if (code != TRANSACTION_CHECK_PERMISSION
                    && code != TRANSACTION_REQUEST_RESOURCE
                    && code != TRANSACTION_RELEASE_RESOURCE) {
                return super.onTransact(code, data, reply, flags);
            }

            data.enforceInterface(DESCRIPTOR);
            final int uid = Binder.getCallingUid();
            if (uid != Process.CAMERASERVER_UID && uid != Process.SYSTEM_UID) {
                Slog.w(TAG, "Rejecting OSense request from uid " + uid);
                reply.writeInt(0);
                return true;
            }

            if (code == TRANSACTION_CHECK_PERMISSION) {
                reply.writeInt(1);
                return true;
            }

            final int eventId = data.readInt();
            final int targetPid = data.readInt();
            data.readString(); // Native caller identity; stock also ignores this field.
            if (code == TRANSACTION_REQUEST_RESOURCE) {
                final int durationMs = data.readInt();
                synchronized (mLock) {
                    mRequestCount++;
                    mLastEventId = eventId;
                    mLastDurationMs = durationMs;
                }
                reply.writeInt(requestResource(eventId, targetPid, durationMs) ? 1 : 0);
            } else {
                synchronized (mLock) {
                    mReleaseCount++;
                }
                reply.writeInt(releaseResource(eventId, targetPid) ? 1 : 0);
            }
            return true;
        }

        @Override
        protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
            if (!DumpUtils.checkDumpPermission(getContext(), TAG, pw)) {
                return;
            }
            synchronized (mLock) {
                pw.println("Camera OSense compatibility service");
                pw.println("  requests=" + mRequestCount + " releases=" + mReleaseCount);
                pw.println("  lastEventId=" + mLastEventId
                        + " lastDurationMs=" + mLastDurationMs);
                pw.println("  activeStreams=" + mStreamTimeouts.size());
            }
        }
    };

    public OplusCameraOsenseService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        if (ServiceManager.checkService(SERVICE_NAME) != null) {
            Slog.i(TAG, "Stock osensemanager already registered");
            return;
        }
        publishBinderService(SERVICE_NAME, mBinder);
        Slog.i(TAG, "Registered camera OSense compatibility service");
    }

    private static long requestKey(int eventId, int targetPid) {
        return ((long) targetPid << 32) | (eventId & 0xffffffffL);
    }

    private static PowerManagerInternal powerManager() {
        return LocalServices.getService(PowerManagerInternal.class);
    }

    private boolean requestResource(int eventId, int targetPid, int durationMs) {
        final PowerManagerInternal power = powerManager();
        if (power == null || durationMs < 0) {
            return false;
        }

        try {
            if (durationMs < STREAM_THRESHOLD_MS) {
                final int boost = durationMs <= 500 ? Boost.CAMERA_SHOT : Boost.CAMERA_LAUNCH;
                power.setPowerBoost(boost, Math.min(durationMs, MAX_BOOST_MS));
                return true;
            }

            final long key = requestKey(eventId, targetPid);
            synchronized (mLock) {
                final Runnable oldTimeout = mStreamTimeouts.get(key);
                if (oldTimeout != null) {
                    mHandler.removeCallbacks(oldTimeout);
                } else if (mStreamTimeouts.size() == 0) {
                    power.setPowerMode(Mode.CAMERA_STREAMING_MID, true);
                }
                final Runnable timeout = new Runnable() {
                    @Override
                    public void run() {
                        releaseStream(key, this);
                    }
                };
                mStreamTimeouts.put(key, timeout);
                mHandler.postDelayed(timeout, Math.min(durationMs, MAX_STREAM_MS));
            }
            return true;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Could not apply camera performance request", e);
            return false;
        }
    }

    private boolean releaseResource(int eventId, int targetPid) {
        return releaseStream(requestKey(eventId, targetPid), null);
    }

    private boolean releaseStream(long key, Runnable expectedTimeout) {
        final PowerManagerInternal power = powerManager();
        if (power == null) {
            return false;
        }
        try {
            synchronized (mLock) {
                final Runnable timeout = mStreamTimeouts.get(key);
                if (expectedTimeout != null && timeout != expectedTimeout) {
                    return true; // A newer request replaced this timer.
                }
                if (timeout == null) {
                    // Timed boosts expire on their own; there is nothing to release.
                    return true;
                }
                mHandler.removeCallbacks(timeout);
                mStreamTimeouts.remove(key);
                if (mStreamTimeouts.size() == 0) {
                    power.setPowerMode(Mode.CAMERA_STREAMING_MID, false);
                }
            }
            return true;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Could not release camera performance request", e);
            return false;
        }
    }
}
