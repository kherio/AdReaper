package tw.fatminmin.xposed.minminguard.next.blocker;

import android.content.ContentResolver;
import android.provider.Settings;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Makes the advertising ID look like the user opted out of ad personalization (all zeros and
 * "limit ad tracking" on), the same answer Android gives when the ID is reset to zero. Ad SDKs
 * then cannot profile the device and many refuse to serve personalized ads at all.
 *
 * It covers the Play Services client (AdvertisingIdClient.getAdvertisingIdInfo) and apps that
 * read the "advertising_id" system setting directly.
 */
public final class AdIdBlocking
{
    private static final String ZERO_ID = "00000000-0000-0000-0000-000000000000";
    private static final long REPORT_INTERVAL_MS = 30000;
    private static volatile long lastReport;

    private AdIdBlocking()
    {
    }

    public static void install(final String pkg, XC_LoadPackage.LoadPackageParam lpparam)
    {
        try
        {
            final Class<?> client = XposedHelpers.findClassIfExists(
                    "com.google.android.gms.ads.identifier.AdvertisingIdClient", lpparam.classLoader);
            final Class<?> info = XposedHelpers.findClassIfExists(
                    "com.google.android.gms.ads.identifier.AdvertisingIdClient$Info", lpparam.classLoader);
            if (client != null && info != null)
            {
                XposedBridge.hookAllMethods(client, "getAdvertisingIdInfo", new XC_MethodHook()
                {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param)
                    {
                        try
                        {
                            param.setResult(XposedHelpers.newInstance(info, ZERO_ID, true));
                            report(pkg);
                        }
                        catch (Throwable e)
                        {
                            Util.log(pkg, "AdIdBlocking: " + e);
                        }
                    }
                });
            }
        }
        catch (Throwable e)
        {
            Util.log(pkg, "AdIdBlocking (client): " + e);
        }

        try
        {
            XposedHelpers.findAndHookMethod(Settings.Secure.class, "getString",
                    ContentResolver.class, String.class, new XC_MethodHook()
                    {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param)
                        {
                            if ("advertising_id".equals(param.args[1]))
                            {
                                param.setResult(ZERO_ID);
                                report(pkg);
                            }
                        }
                    });
        }
        catch (Throwable e)
        {
            Util.log(pkg, "AdIdBlocking (settings): " + e);
        }
    }

    private static void report(String pkg)
    {
        long now = System.currentTimeMillis();
        if (now - lastReport < REPORT_INTERVAL_MS) return;
        lastReport = now;
        Util.notifyBlocked(pkg, "Ad ID", 1, "advertising id request");
    }
}
