package tw.fatminmin.xposed.minminguard.next.blocker;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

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
                    scan(pkg, lpparam, full);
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

    private static void scan(final String pkg, XC_LoadPackage.LoadPackageParam lpparam, boolean full)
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

        ClassLoader cl = lpparam.classLoader;
        List<String> names = classNames(cl);
        String source = "ART";
        if (names.isEmpty())
        {
            // Newer Android versions hide the loader's dex list: read the APK dex files instead.
            names = namesFromApks(lpparam);
            source = "APK";
        }

        int classes = 0, hooks = 0, inSdk = 0;
        List<String> sample = new ArrayList<>();
        for (String name : names)
        {
            if (hooks >= MAX_HOOKS) break;
            if (full ? !SdkNames.isKnownSdk(name) : !SdkNames.isVideoAdSdk(name)) continue;
            inSdk++;
            String simple = name.substring(name.lastIndexOf('.') + 1);
            try
            {
                Class<?> c = Class.forName(name, false, cl); // no static initializers run
                int before = hooks;
                if (sample.size() < 4 && Inspector.isEnabled())
                {
                    StringBuilder sb = new StringBuilder(name).append(":");
                    int n = 0;
                    for (Method m : c.getDeclaredMethods())
                    {
                        if (n++ >= 8) break;
                        sb.append(' ').append(m.getName());
                    }
                    sample.add(sb.toString());
                }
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
            XposedBridge.log("[AdReaper/AutoHook] " + pkg + ": scanned " + names.size() + " classes (" + source
                    + "), " + inSdk + " in ad SDK packages, " + hooks + " methods hooked in " + classes + " classes");
            if (hooks == 0)
            {
                for (String line : sample)
                {
                    XposedBridge.log("[AdReaper/AutoHook]   no match, methods are: " + line);
                }
            }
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

    /** Class names read straight from the dex files of the APK and its splits. */
    private static List<String> namesFromApks(XC_LoadPackage.LoadPackageParam lp)
    {
        List<String> out = new ArrayList<>();
        List<String> apks = new ArrayList<>();
        if (lp.appInfo != null)
        {
            if (lp.appInfo.sourceDir != null) apks.add(lp.appInfo.sourceDir);
            if (lp.appInfo.splitSourceDirs != null) apks.addAll(Arrays.asList(lp.appInfo.splitSourceDirs));
        }
        for (String apk : apks)
        {
            try
            {
                ZipFile zip = new ZipFile(apk);
                try
                {
                    Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements())
                    {
                        ZipEntry e = en.nextElement();
                        String n = e.getName();
                        if (n.indexOf('/') < 0 && n.startsWith("classes") && n.endsWith(".dex") && e.getSize() < 48L * 1024 * 1024)
                        {
                            InputStream in = zip.getInputStream(e);
                            try
                            {
                                dexClassNames(readAll(in), out);
                            }
                            finally
                            {
                                in.close();
                            }
                        }
                    }
                }
                finally
                {
                    zip.close();
                }
            }
            catch (Throwable ignored)
            {
            }
        }
        return out;
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException
    {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[64 * 1024];
        int r;
        while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
        return bos.toByteArray();
    }

    /** Lists the classes defined in a dex file by walking class_defs -> type_ids -> string_ids. */
    private static void dexClassNames(byte[] b, List<String> out)
    {
        if (b.length < 0x70 || b[0] != 'd' || b[1] != 'e' || b[2] != 'x') return;
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        int strOff = bb.getInt(0x3C);
        int typeOff = bb.getInt(0x44);
        int clsSize = bb.getInt(0x60);
        int clsOff = bb.getInt(0x64);
        try
        {
            for (int i = 0; i < clsSize; i++)
            {
                int typeIdx = bb.getInt(clsOff + 32 * i);
                int descIdx = bb.getInt(typeOff + 4 * typeIdx);
                int p = bb.getInt(strOff + 4 * descIdx);
                while ((b[p] & 0x80) != 0) p++; // skip the uleb128 length
                p++;
                int start = p;
                while (b[p] != 0) p++;
                if (b[start] == 'L' && b[p - 1] == ';')
                {
                    out.add(new String(b, start + 1, p - start - 2, "UTF-8").replace('/', '.'));
                }
            }
        }
        catch (Throwable ignored)
        {
        }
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
