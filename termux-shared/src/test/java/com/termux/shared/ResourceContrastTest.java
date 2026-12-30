package com.termux.shared;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.*;

public class ResourceContrastTest {

    private static final double WCAG_AA_NORMAL_TEXT = 4.5;

    private static File resFile(String relativePath) {
        File direct = new File("src/main/res/" + relativePath);
        if (direct.isFile()) return direct;
        return new File("termux-shared/src/main/res/" + relativePath);
    }

    private static Document parseXml(File file) throws Exception {
        assertTrue("Expected resource file: " + file.getAbsolutePath(), file.isFile());
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(file);
    }

    private static Map<String, String> loadColors(File file) throws Exception {
        Document doc = parseXml(file);
        NodeList nodes = doc.getElementsByTagName("color");
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            Element el = (Element) nodes.item(i);
            map.put(el.getAttribute("name"), el.getTextContent().trim());
        }
        return map;
    }

    private static String findStyleItem(Document doc, String styleName, String itemName) {
        NodeList styles = doc.getElementsByTagName("style");
        for (int i = 0; i < styles.getLength(); i++) {
            Element style = (Element) styles.item(i);
            if (!styleName.equals(style.getAttribute("name"))) continue;
            NodeList items = style.getElementsByTagName("item");
            for (int j = 0; j < items.getLength(); j++) {
                Element item = (Element) items.item(j);
                if (itemName.equals(item.getAttribute("name"))) {
                    return item.getTextContent().trim();
                }
            }
        }
        return null;
    }

    private static boolean hasStyle(Document doc, String styleName) {
        NodeList styles = doc.getElementsByTagName("style");
        for (int i = 0; i < styles.getLength(); i++) {
            Element style = (Element) styles.item(i);
            if (styleName.equals(style.getAttribute("name"))) return true;
        }
        return false;
    }

    private static double relativeLuminance(String hex) {
        String clean = hex.startsWith("#") ? hex.substring(1) : hex;
        if (clean.length() == 8) clean = clean.substring(2);
        double r = linearize(Integer.parseInt(clean.substring(0, 2), 16) / 255.0);
        double g = linearize(Integer.parseInt(clean.substring(2, 4), 16) / 255.0);
        double b = linearize(Integer.parseInt(clean.substring(4, 6), 16) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double linearize(double channel) {
        return channel <= 0.03928 ? channel / 12.92 : Math.pow((channel + 0.055) / 1.055, 2.4);
    }

    private static double contrastRatio(String hexA, String hexB) {
        double lumA = relativeLuminance(hexA);
        double lumB = relativeLuminance(hexB);
        double lighter = Math.max(lumA, lumB);
        double darker = Math.min(lumA, lumB);
        return (lighter + 0.05) / (darker + 0.05);
    }

    @Test
    public void dialogStylesAndThemesMeetWcagAaContrast() throws Exception {
        Map<String, String> dayColors = loadColors(resFile("values/colors.xml"));
        Map<String, String> nightColors = loadColors(resFile("values-night/colors.xml"));
        Document stylesDoc = parseXml(resFile("values/styles.xml"));
        Document themesDoc = parseXml(resFile("values/themes.xml"));
        Document nightThemesDoc = parseXml(resFile("values-night/themes.xml"));
        Document dialogDoc = parseXml(resFile("layout/dialog_show_message.xml"));

        // R17-10: Dark dialog link color uses blue_link_dark (>= 4.5:1 on dark surfaces)
        assertEquals("@color/blue_link_dark",
            findStyleItem(stylesDoc, "BaseDialog.Message.Text.Dark", "android:textColorLink"));
        assertTrue(contrastRatio(dayColors.get("blue_link_dark"), "#121212") >= WCAG_AA_NORMAL_TEXT);
        assertTrue(contrastRatio(dayColors.get("blue_link_dark"), "#212121") >= WCAG_AA_NORMAL_TEXT);

        // R17-11: Red dialog title panels use red_800 with white title text (>= 4.5:1) in both day and night overlays
        assertEquals("@color/red_800", findStyleItem(stylesDoc, "BaseDialog.Title.Panel", "android:background"));
        assertEquals("@android:color/white", findStyleItem(stylesDoc, "BaseDialog.Title.Text", "android:textColor"));
        assertEquals("@style/BaseDialog.Title.Text",
            findStyleItem(themesDoc, "ThemeOverlay.BaseDialog.Light", "materialAlertDialogTitleTextStyle"));
        assertEquals("@style/BaseDialog.Title.Text",
            findStyleItem(nightThemesDoc, "ThemeOverlay.BaseDialog.DayNight", "materialAlertDialogTitleTextStyle"));
        assertEquals("@color/red_800", findStyleItem(themesDoc, "ThemeOverlay.BaseDialog.Light", "colorPrimary"));
        Element titleHeader = (Element) dialogDoc.getElementsByTagName("LinearLayout").item(1);
        assertEquals("@color/red_800",
            titleHeader.getAttributeNS("http://schemas.android.com/apk/res/android", "background"));
        assertTrue(contrastRatio(dayColors.get("red_800"), "#FFFFFF") >= WCAG_AA_NORMAL_TEXT);

        // R17-15: red_error_link meets WCAG AA on light (day) and dark (night) surfaces
        assertTrue(contrastRatio(dayColors.get("red_error_link"), "#FFFFFF") >= WCAG_AA_NORMAL_TEXT);
        assertNotNull("values-night/colors.xml must define a bright night red_error_link",
            nightColors.get("red_error_link"));
        assertTrue(contrastRatio(nightColors.get("red_error_link"), "#121212") >= WCAG_AA_NORMAL_TEXT);
        assertTrue(contrastRatio(nightColors.get("red_error_link"), "#212121") >= WCAG_AA_NORMAL_TEXT);

        // R17-16: Dead shared resources removed while termux-api-referenced ic_settings and keep.xml stay intact
        assertFalse(hasStyle(themesDoc, "ThemeOverlay.MessageDialog.DayNight"));
        assertFalse("Unused ic_info.xml must be removed", resFile("drawable/ic_info.xml").exists());
        assertTrue("ic_settings.xml is used by termux-api and must remain", resFile("drawable/ic_settings.xml").exists());
        assertTrue("raw/keep.xml must remain", resFile("raw/keep.xml").exists());
    }
}
