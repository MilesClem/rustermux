package dev.milesarch.rustermux.shared.android;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.UserHandle;
import android.os.UserManager;

import androidx.annotation.Nullable;

/** Package and installation data used by the terminal and bootstrap. */
public final class PackageUtils {
    private PackageUtils() {}

    @Nullable
    public static PackageInfo getPackageInfoForPackage(Context context, int flags) {
        return getPackageInfoForPackage(context, context.getPackageName(), flags);
    }

    @Nullable
    public static PackageInfo getPackageInfoForPackage(Context context, String packageName) {
        return getPackageInfoForPackage(context, packageName, 0);
    }

    @Nullable
    private static PackageInfo getPackageInfoForPackage(Context context, String packageName, int flags) {
        try {
            return context.getPackageManager().getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags));
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return null;
        }
    }

    public static String getAppNameForPackage(Context context) {
        return context.getApplicationInfo().loadLabel(context.getPackageManager()).toString();
    }

    public static boolean isAppInstalledOnExternalStorage(Context context) {
        return (context.getApplicationInfo().flags & ApplicationInfo.FLAG_EXTERNAL_STORAGE) != 0;
    }

    @Nullable
    public static String getVersionNameForPackage(Context context) {
        PackageInfo info = getPackageInfoForPackage(context, 0);
        return info == null ? null : info.versionName;
    }

    @Nullable
    public static Long getUserIdForPackage(Context context) {
        UserManager manager = context.getSystemService(UserManager.class);
        return manager == null ? null : manager.getSerialNumberForUser(
            UserHandle.getUserHandleForUid(context.getApplicationInfo().uid));
    }

    public static boolean isCurrentUserThePrimaryUser(Context context) {
        Long serial = getUserIdForPackage(context);
        return serial != null && serial == 0;
    }
}
