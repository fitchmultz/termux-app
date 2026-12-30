package com.termux.app;

import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;

import com.termux.app.activities.HelpActivity;
import com.termux.app.api.file.FileReceiverActivity;
import com.termux.shared.activities.ReportActivity;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = TestApplication.class)
public class ManifestAndBaselineProfileTest {

    private static final int FOLD_CONFIG_CHANGES =
        ActivityInfo.CONFIG_ORIENTATION
            | ActivityInfo.CONFIG_SCREEN_SIZE
            | ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
            | ActivityInfo.CONFIG_DENSITY
            | ActivityInfo.CONFIG_SCREEN_LAYOUT
            | ActivityInfo.CONFIG_KEYBOARD
            | ActivityInfo.CONFIG_KEYBOARD_HIDDEN
            | ActivityInfo.CONFIG_NAVIGATION;

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final Pattern CLASS_RULE = Pattern.compile("^L([^;]+);$");
    private static final Pattern METHOD_RULE = Pattern.compile("^[HSP]+L([^;]+);->([^(]+)(\\(.+)$");

    @Test
    public void reportActivityIsExplicitlyNotExported() throws Exception {
        File manifest = new File("src/main/AndroidManifest.xml");
        if (!manifest.isFile()) {
            manifest = new File("app/src/main/AndroidManifest.xml");
        }
        assertTrue("AndroidManifest.xml must exist", manifest.isFile());

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        Document doc = factory.newDocumentBuilder().parse(manifest);
        NodeList activities = doc.getElementsByTagName("activity");
        Element reportActivity = null;
        for (int i = 0; i < activities.getLength(); i++) {
            Element el = (Element) activities.item(i);
            String name = el.getAttributeNS(ANDROID_NS, "name");
            if (".shared.activities.ReportActivity".equals(name) || ReportActivity.class.getName().equals(name)) {
                reportActivity = el;
                break;
            }
        }
        assertNotNull("ReportActivity declaration must exist in AndroidManifest.xml", reportActivity);
        assertTrue(
            "ReportActivity must explicitly declare android:exported in AndroidManifest.xml",
            reportActivity.hasAttributeNS(ANDROID_NS, "exported"));
        assertEquals(
            "ReportActivity must explicitly set android:exported=\"false\"",
            "false",
            reportActivity.getAttributeNS(ANDROID_NS, "exported"));

        PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
        ComponentName component = new ComponentName(RuntimeEnvironment.getApplication(), ReportActivity.class);
        ActivityInfo info = pm.getActivityInfo(component, 0);
        assertFalse("ReportActivity must resolve as exported=false", info.exported);
    }

    @Test
    public void helpActivityDeclaresFoldConfigChanges() throws Exception {
        PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
        ComponentName component = new ComponentName(RuntimeEnvironment.getApplication(), HelpActivity.class);
        ActivityInfo info = pm.getActivityInfo(component, 0);
        assertEquals(
            "HelpActivity must handle Fold configuration changes without recreating WebView",
            FOLD_CONFIG_CHANGES,
            info.configChanges & FOLD_CONFIG_CHANGES);
    }

    @Test
    public void fileReceiverAndAliasesDeclareFoldConfigChanges() throws Exception {
        PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
        String pkg = RuntimeEnvironment.getApplication().getPackageName();

        ActivityInfo target = pm.getActivityInfo(new ComponentName(pkg, FileReceiverActivity.class.getName()), 0);
        assertEquals(
            "FileReceiverActivity must handle Fold configuration changes",
            FOLD_CONFIG_CHANGES,
            target.configChanges & FOLD_CONFIG_CHANGES);

        for (String alias : new String[]{
            "com.termux.app.api.file.FileShareReceiverActivity",
            "com.termux.app.api.file.FileViewReceiverActivity"
        }) {
            ActivityInfo aliasInfo = pm.getActivityInfo(new ComponentName(pkg, alias), 0);
            assertEquals("Alias " + alias + " must target FileReceiverActivity",
                FileReceiverActivity.class.getName(), aliasInfo.targetActivity);
            assertEquals(
                "Alias " + alias + " must inherit Fold configuration changes from FileReceiverActivity",
                FOLD_CONFIG_CHANGES,
                aliasInfo.configChanges & FOLD_CONFIG_CHANGES);
        }
    }

    @Test
    public void baselineProfileTermuxDescriptorsResolveToCompiledMethods() throws Exception {
        File profile = new File("src/main/baseline-prof.txt");
        if (!profile.isFile()) {
            profile = new File("app/src/main/baseline-prof.txt");
        }
        assertTrue("baseline-prof.txt must exist at " + profile.getAbsolutePath(), profile.isFile());

        List<String> lines = Files.readAllLines(profile.toPath(), StandardCharsets.UTF_8);
        List<String> errors = new ArrayList<>();
        int checkedRules = 0;

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty() || line.startsWith("#")) continue;

            Matcher classMatcher = CLASS_RULE.matcher(line);
            if (classMatcher.matches()) {
                String internalName = classMatcher.group(1);
                if (!internalName.startsWith("com/termux/")) continue;
                checkedRules++;
                try {
                    Class.forName(internalName.replace('/', '.'));
                } catch (ClassNotFoundException e) {
                    errors.add("Line " + (i + 1) + ": missing class " + internalName);
                }
                continue;
            }

            Matcher methodMatcher = METHOD_RULE.matcher(line);
            if (methodMatcher.matches()) {
                String internalName = methodMatcher.group(1);
                if (!internalName.startsWith("com/termux/")) continue;
                String methodName = methodMatcher.group(2);
                String descriptor = methodMatcher.group(3);
                checkedRules++;
                try {
                    Class<?> clazz = Class.forName(internalName.replace('/', '.'));
                    if (!hasDeclaredMember(clazz, methodName, descriptor)) {
                        errors.add("Line " + (i + 1) + ": unresolved descriptor " + line);
                    }
                } catch (ClassNotFoundException e) {
                    errors.add("Line " + (i + 1) + ": missing class for " + line);
                }
                continue;
            }

            errors.add("Line " + (i + 1) + ": unparseable baseline profile rule: " + line);
        }

        assertTrue(
            "baseline-prof.txt must include current TerminalRenderer.drawRuns descriptor",
            lines.contains("HSPLcom/termux/view/TerminalRenderer;->drawRuns(Landroid/graphics/Canvas;[CIIII)V"));
        assertFalse(
            "baseline-prof.txt must not retain stale TerminalRenderer.drawRuns descriptor",
            lines.contains("HSPLcom/termux/view/TerminalRenderer;->drawRuns(Landroid/graphics/Canvas;[CII[II)V"));
        assertTrue("Expected at least 100 com/termux baseline-prof rules, found " + checkedRules, checkedRules >= 100);
        assertTrue("Stale baseline-prof.txt entries:\n" + String.join("\n", errors), errors.isEmpty());
    }

    private static boolean hasDeclaredMember(Class<?> clazz, String name, String expectedDescriptor) {
        if ("<init>".equals(name)) {
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                if (expectedDescriptor.equals(toDescriptor(ctor.getParameterTypes(), void.class))) {
                    return true;
                }
            }
            return false;
        }
        for (Method method : clazz.getDeclaredMethods()) {
            if (name.equals(method.getName())
                && expectedDescriptor.equals(toDescriptor(method.getParameterTypes(), method.getReturnType()))) {
                return true;
            }
        }
        return false;
    }

    private static String toDescriptor(Class<?>[] paramTypes, Class<?> returnType) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> param : paramTypes) {
            sb.append(typeDescriptor(param));
        }
        sb.append(')').append(typeDescriptor(returnType));
        return sb.toString();
    }

    private static String typeDescriptor(Class<?> type) {
        if (type == void.class) return "V";
        if (type == boolean.class) return "Z";
        if (type == byte.class) return "B";
        if (type == char.class) return "C";
        if (type == short.class) return "S";
        if (type == int.class) return "I";
        if (type == long.class) return "J";
        if (type == float.class) return "F";
        if (type == double.class) return "D";
        if (type.isArray()) return type.getName().replace('.', '/');
        return "L" + type.getName().replace('.', '/') + ";";
    }
}
