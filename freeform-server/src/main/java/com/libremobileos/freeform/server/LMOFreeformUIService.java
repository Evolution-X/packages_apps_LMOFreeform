package com.libremobileos.freeform.server;

import static android.os.Process.SYSTEM_UID;

import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManagerInternal;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.util.Slog;
import android.view.Surface;

import com.android.server.ServiceThread;
import com.libremobileos.freeform.ILMOFreeformDisplayCallback;
import com.libremobileos.freeform.ILMOFreeformUIService;
import com.libremobileos.freeform.server.ui.FreeformWindowManager;

public class LMOFreeformUIService extends ILMOFreeformUIService.Stub {

    private static final String TAG = "LMOFreeform/LMOFreeformUIService";
    private static final String SERVICE_NAME = "lmo_freeform";
    private static final String START_FREEFORM_PERMISSION =
            "com.libremobileos.permission.START_FREEFORM";

    private Context systemContext = null;
    private DisplayManagerInternal displayManager = null;
    private LMOFreeformService lmoFreeformService = null;
    // Freeform windows live inside system_server, so hosting them on the main looper means
    // every slow bit of freeform work (layout inflation, icon loading, input injection) freezes
    // the whole system and can even make system_server ANR. Give them their own looper instead.
    private Handler handler = null;

    // Accessed only on the freeform UI handler.
    private RecentsClient mRecentsClient;
    private boolean mLegacyRecentsVisible;

    public LMOFreeformUIService(Context context, DisplayManagerInternal displayManager, LMOFreeformService lmoFreeformService) {
        if (null == context || null == displayManager || null == lmoFreeformService) return;

        this.systemContext = context;
        this.displayManager = displayManager;
        this.lmoFreeformService = lmoFreeformService;
        ServiceThread thread = new ServiceThread(
                "LMOFreeformUIService", Process.THREAD_PRIORITY_DISPLAY, true /*allowIo*/);
        thread.start();
        handler = thread.getThreadHandler();

        SystemServiceHolder.init();
        try {
            ServiceManager.addService(SERVICE_NAME, this);
            Slog.i(TAG, "add SystemService: " + ServiceManager.getService(SERVICE_NAME));
        } catch (Exception e) {
            Slog.e(TAG, "add " + SERVICE_NAME + " service failed: " + e);
        }
    }

    @Override
    public void startAppInFreeform(
            String packageName, String activityName, int userId, int taskId,
            PendingIntent pendingIntent, int width, int height, int densityDpi) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        Slog.d(TAG, "startAppInLMOFreeform: " + packageName + "/" + activityName + ", taskId=" + taskId);
        handler.post(() -> FreeformWindowManager.addWindow(handler, systemContext,
                packageName, activityName, userId, taskId, pendingIntent, width, height, densityDpi));
    }

    @Override
    public void removeFreeform(String freeformId) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        handler.post(() -> FreeformWindowManager.closeWindow(freeformId));
    }

    @Override
    public void createFreeformInUser(
            String name, int width, int height, int densityDpi, float refreshRate,
            long presentationDeadlineNanos, boolean secure, boolean ownContentOnly,
            boolean shouldShowSystemDecorations, Surface surface,
            ILMOFreeformDisplayCallback callback
    ) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        displayManager.createFreeformLocked(
                name, callback,
                width, height, densityDpi,
                secure, ownContentOnly, shouldShowSystemDecorations,
                surface, refreshRate, presentationDeadlineNanos
        );
    }

    @Override
    public void resizeFreeform(IBinder appToken, int width, int height, int densityDpi) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        displayManager.resizeFreeform(appToken, width, height, densityDpi);
    }

    @Override
    public void releaseFreeform(IBinder appToken) {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        displayManager.releaseFreeform(appToken);
    }

    @Override
    public boolean ping() {
        if (Binder.getCallingUid() != SYSTEM_UID) {
            throw new SecurityException("Caller must be system");
        }
        // need inputManager is not null
        return lmoFreeformService.isRunning();
    }

    @Override
    public void setRecentsVisible(boolean visible) {
        enforceCanReportRecents();
        handler.post(() -> {
            mLegacyRecentsVisible = visible;
            updateRecentsVisibility();
        });
    }

    @Override
    public void setRecentsVisibilityForClient(IBinder clientToken, boolean visible) {
        if (clientToken == null) {
            throw new IllegalArgumentException("Missing recents client token");
        }
        final int uid = Binder.getCallingUid();
        if (visible) {
            enforceCanReportRecents();
            handler.post(() -> showRecentsForClient(clientToken, uid));
        } else {
            handler.post(() -> {
                if (mRecentsClient != null && mRecentsClient.token.equals(clientToken)
                        && mRecentsClient.uid == uid) {
                    clearRecentsClient(mRecentsClient);
                }
            });
        }
    }

    private void showRecentsForClient(IBinder clientToken, int uid) {
        if (mRecentsClient != null && mRecentsClient.token.equals(clientToken)
                && mRecentsClient.uid == uid) {
            return;
        }

        final RecentsClient client = new RecentsClient(clientToken, uid);
        try {
            clientToken.linkToDeath(client, 0);
        } catch (RemoteException e) {
            return;
        }
        if (mRecentsClient != null) {
            mRecentsClient.token.unlinkToDeath(mRecentsClient, 0);
        }
        mRecentsClient = client;
        updateRecentsVisibility();
    }

    private void clearRecentsClient(RecentsClient client) {
        if (mRecentsClient != client) {
            return;
        }
        client.token.unlinkToDeath(client, 0);
        mRecentsClient = null;
        updateRecentsVisibility();
    }

    private void updateRecentsVisibility() {
        FreeformWindowManager.setRecentsVisible(mLegacyRecentsVisible || mRecentsClient != null);
    }

    private final class RecentsClient implements IBinder.DeathRecipient {
        final IBinder token;
        final int uid;

        RecentsClient(IBinder token, int uid) {
            this.token = token;
            this.uid = uid;
        }

        @Override
        public void binderDied() {
            handler.post(() -> clearRecentsClient(this));
        }
    }

    private void enforceCanReportRecents() {
        final int callingUid = Binder.getCallingUid();
        if (callingUid == SYSTEM_UID) {
            return;
        }
        systemContext.enforceCallingPermission(START_FREEFORM_PERMISSION,
                "Reporting freeform recents visibility");
        final long ident = Binder.clearCallingIdentity();
        try {
            final int userId = UserHandle.getUserId(callingUid);
            final Intent homeIntent = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME);
            final ResolveInfo home = systemContext.getPackageManager().resolveActivityAsUser(
                    homeIntent, PackageManager.MATCH_DEFAULT_ONLY, userId);
            if (userId != ActivityManager.getCurrentUser() || home == null
                    || home.activityInfo == null
                    || home.activityInfo.applicationInfo.uid != callingUid) {
                throw new SecurityException("Caller must be the current user's home app");
            }
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }
}
