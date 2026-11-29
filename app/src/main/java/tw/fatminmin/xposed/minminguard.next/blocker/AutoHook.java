package tw.fatminmin.xposed.minminguard.next.blocker;

import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import dalvik.system.DexFile;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hooks ad loading methods of SDK classes found in the app. In aggressive mode it covers every
 * known ad SDK; otherwise only the video ad SDK (IMA: requestAds), which fixed rules cannot name
 * because its implementation classes are obfuscated. Instead of relying on a fixed list of class names, it walks the classes
 * of the app, picks those that belong to a known ad SDK (by package prefix) and hooks the
 * methods that load or show ads, whatever the exact class is called in that SDK version.
 *
 * It runs on a background thread so it does not slow the app start, and it is capped so a huge
 * SDK tree cannot make the process heavy.
 */
public final class AutoHook
{
    private static final int MAX_HOOKS = 600;

    /** Method names that are ad loaders / presenters in any class of an ad SDK. */
    private static final Set<String> STRONG = new HashSet<>(Arrays.asList(
            "loadAd", "loadAds", "showAd", "showAds", "fetchAd", "fetchAds", "requestAd", "requestAds",
            "loadInterstitial", "loadInterstitialAd", "showInterstitial", "showInterstitialAd",
            "loadRewarded", "loadRewardedAd", "showRewardedAd", "loadBanner", "loadBannerAd",
            "loadNativeAd", "loadAppOpenAd", "showAppOpenAd", "loadFullscreenAd", "showFullscreenAd"));

    /** Generic names, only hooked in classes whose own name says "ad". */
    private static final Set<String> WEAK = new HashSet<>(Arrays.asList("load", "show", "fetch", "request"));

    private static final Pattern AD_CLASS = Pattern.compile(
            "(^|[a-z0-9_$])Ad([A-Z0-9_$]|s|$)|Interstitial|Banner|Rewarded|AppOpen|NativeAd");
    private static final Pattern NOT_AD_CLASS = Pattern.compile(
            "Listener|Callback|Builder|Config|Options|Util|Helper|Adapter|Manager|Settings|Params");

    private AutoHook()
    {
    }

    public static void install(final String pkg, final XC_LoadPackage.LoadPackageParam lpparam, final boolean full)
    {
        Thread t = new Thread(new Runnable()
        {
            @Override
            public void run()
            {
                try
                {
                    scan(pkg, lpparam.classLoader, full);
                }
                catch (Throwable e)
                {
                    Util.log(pkg, "AutoHook: " + e);
                }
            }
        }, "AdReaper-autohook");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void scan(final String pkg, ClassLoader cl, boolean full)
    {
        final XC_MethodHook hook = new XC_MethodHook()
        {
            @Override
            protected void beforeHookedMethod(MethodHookParam param)
            {
                Member member = param.method;
                String cls = member.getDeclaringClass().getName();
                Util.log(pkg, "AutoHook: blocked " + cls + "#" + member.getName());
                Util.notifyBlocked(pkg, SdkNames.label(cls), 1, cls + "#" + member.getName());
                param.setResult(defaultFor(member instanceof Method ? ((Method) member).getReturnType() : void.class));
            }
        };

        int classes = 0, hooks = 0;
        for (String name : classNames(cl))
        {
            if (hooks >= MAX_HOOKS) break;
            if (full ? !SdkNames.isKnownSdk(name) : !SdkNames.isVideoAdSdk(name)) continue;
            String simple = name.substring(name.lastIndexOf('.') + 1);
            try
            {
                Class<?> c = Class.forName(name, false, cl); // no static initializers run
                int before = hooks;
                boolean adClass = full && AD_CLASS.matcher(simple).find() && !NOT_AD_CLASS.matcher(simple).find();
                for (Method m : c.getDeclaredMethods())
                {
                    int mod = m.getModifiers();
                    if (Modifier.isAbstract(mod) || Modifier.isNative(mod)) continue;
                    String mn = m.getName();
                    if (STRONG.contains(mn) || (adClass && WEAK.contains(mn)))
                    {
                        XposedBridge.hookMethod(m, hook);
                        hooks++;
                    }
                }
                if (hooks > before) classes++;
            }
            catch (Throwable ignored)
            {
                // class with missing dependencies: nothing to hook
            }
        }

        if (Inspector.isEnabled())
        {
            XposedBridge.log("[AdReaper/AutoHook] " + pkg + ": " + hooks + " methods hooked in " + classes + " SDK classes");
        }
    }

    /** Names of every class in the app's dex files (from the class loader's already open dex). */
    @SuppressWarnings("deprecation")
    private static List<String> classNames(ClassLoader cl)
    {
        List<String> out = new ArrayList<>();
        try
        {
            Object pathList = XposedHelpers.getObjectField(cl, "pathList");
            Object[] elements = (Object[]) XposedHelpers.getObjectField(pathList, "dexElements");
            for (Object e : elements)
            {
                Object dex = XposedHelpers.getObjectField(e, "dexFile");
                if (dex instanceof DexFile)
                {
                    Enumeration<String> en = ((DexFile) dex).entries();
                    while (en.hasMoreElements())
                    {
                        out.add(en.nextElement());
                    }
                }
            }
        }
        catch (Throwable ignored)
        {
        }
        return out;
    }

    private static Object defaultFor(Class<?> t)
    {
        if (t == void.class) return null;
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == float.class) return 0f;
        if (t == double.class) return 0d;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        if (t == char.class) return (char) 0;
        return null;
    }
}
