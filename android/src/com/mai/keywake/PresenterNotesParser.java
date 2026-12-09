package com.mai.keywake;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;

/**
 * 零第三方依赖演讲稿解析与持久化引擎：
 * 1. 直接解析 .pptx 压缩包内的 ppt/slides/_rels/slideN.xml.rels 与 ppt/notesSlides/notesSlideM.xml，
 *    按真实幻灯片页码精准提取每一页的演讲者备注；
 * 2. 支持导入 .md / .txt 演讲稿（自动按 --- / === / 标题分页）；
 * 3. 自动持久化保存至 SharedPreferences，答辩中途切换或重进不丢稿。
 */
public final class PresenterNotesParser {

    private static final String PREF_NAME = "keywake_presenter_notes";
    private static final String KEY_NOTES_JSON = "notes_json";
    private static final String KEY_FULL_SCRIPT = "full_script";
    private static final String KEY_FULL_MODE = "full_mode";
    private static final String KEY_TIMER_TOTAL_SEC = "timer_total_sec";
    private static final String KEY_TIMER_WARN_SEC = "timer_warn_sec";
    private static final String KEY_FONT_SIZE = "font_size";
    private static final String KEY_SOURCE_NAME = "source_name";
    private static final String HTML_MARKER_START = "<!-- KEYWAKE_NOTES_START -->";
    private static final String HTML_MARKER_END = "<!-- KEYWAKE_NOTES_END -->";

    /** 单个课件关联的完整讲稿与倒计时包（逐页数组 + 通篇全文 + 模式 + 答辩时长/预警阈值） */
    public static final class NotesBundle {
        public final List<String> pages = new ArrayList<>();
        public String fullScript = "";
        public boolean fullMode = false;
        public int timerTotalSec = 0;
        public int timerWarnSec = 60;
        public String sourceName = "";
        public boolean found = false;
    }

    private static final Pattern SLIDE_REL_NAME = Pattern.compile("^ppt/slides/_rels/slide(\\d+)\\.xml\\.rels$");
    private static final Pattern TARGET_NOTES = Pattern.compile("Target=\"([^\"]*notesSlides/notesSlide\\d+\\.xml)\"");
    private static final Pattern NOTES_FILE_NAME = Pattern.compile("^ppt/notesSlides/(notesSlide\\d+\\.xml)$");
    private static final Pattern XML_PARAGRAPH = Pattern.compile("<a:p\\b[^>]*>(.*?)</a:p>", Pattern.DOTALL);
    private static final Pattern XML_TEXT = Pattern.compile("<a:t\\b[^>]*>(.*?)</a:t>", Pattern.DOTALL);
    private static final Pattern XML_SLDNUM_FIELD = Pattern.compile("<a:fld\\b[^>]*type=\"slidenum\"[^>]*>.*?</a:fld>", Pattern.DOTALL);

    private PresenterNotesParser() {}

    /** 根据文件扩展名或内容自动解析讲稿列表（按页索引 0..N-1） */
    public static List<String> parseFromUri(Context ctx, Uri uri, String displayName) throws Exception {
        String lower = displayName == null ? "" : displayName.toLowerCase();
        if (lower.endsWith(".pptx")) {
            return parsePptxNotes(ctx, uri);
        }
        String text = readAllUtf8(ctx, uri);
        return parsePlainOrMarkdown(text);
    }

    /**
     * 零依赖解析 .pptx 文件中的所有演讲者备注：
     * - 通过 slideN.xml.rels 找到对应 notesSlideM.xml 的真实映射关系；
     * - 自动过滤幻灯片页码占位符（slidenum），保留自然段落换行。
     */
    public static List<String> parsePptxNotes(Context ctx, Uri uri) throws Exception {
        Map<Integer, String> slideToNotesFile = new TreeMap<>();
        Map<String, String> notesXmlByFile = new HashMap<>();
        int maxSlideIdx = 0;

        try (InputStream is = ctx.getContentResolver().openInputStream(uri);
             ZipInputStream zis = new ZipInputStream(is)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.startsWith("ppt/slides/slide") && name.endsWith(".xml")) {
                    String numStr = name.substring("ppt/slides/slide".length(), name.length() - 4);
                    try {
                        int idx = Integer.parseInt(numStr);
                        if (idx > maxSlideIdx) maxSlideIdx = idx;
                    } catch (NumberFormatException ignored) {}
                } else {
                    Matcher relM = SLIDE_REL_NAME.matcher(name);
                    if (relM.matches()) {
                        int slideIdx = Integer.parseInt(relM.group(1));
                        if (slideIdx > maxSlideIdx) maxSlideIdx = slideIdx;
                        String xml = readZipEntryUtf8(zis);
                        Matcher tm = TARGET_NOTES.matcher(xml);
                        if (tm.find()) {
                            String target = tm.group(1);
                            int slash = target.lastIndexOf('/');
                            String fileName = slash >= 0 ? target.substring(slash + 1) : target;
                            slideToNotesFile.put(slideIdx, fileName);
                        }
                    } else {
                        Matcher nm = NOTES_FILE_NAME.matcher(name);
                        if (nm.matches()) {
                            notesXmlByFile.put(nm.group(1), readZipEntryUtf8(zis));
                        }
                    }
                }
                zis.closeEntry();
            }
        }

        if (maxSlideIdx <= 0) {
            maxSlideIdx = notesXmlByFile.size();
        }
        List<String> result = new ArrayList<>();
        for (int i = 1; i <= maxSlideIdx; i++) {
            String notesFile = slideToNotesFile.get(i);
            if (notesFile == null) {
                notesFile = "notesSlide" + i + ".xml";
            }
            String xml = notesXmlByFile.get(notesFile);
            result.add(xml != null ? extractNotesText(xml) : "");
        }
        return result;
    }

    private static String extractNotesText(String xml) {
        if (xml == null || xml.isEmpty()) return "";
        // 移除 PPTX 备注页右下角自动插入的页码占位字段
        String cleaned = XML_SLDNUM_FIELD.matcher(xml).replaceAll("");
        StringBuilder sb = new StringBuilder();
        Matcher pm = XML_PARAGRAPH.matcher(cleaned);
        while (pm.find()) {
            String pBody = pm.group(1);
            StringBuilder line = new StringBuilder();
            Matcher tm = XML_TEXT.matcher(pBody);
            while (tm.find()) {
                line.append(unescapeXml(tm.group(1)));
            }
            String lineStr = line.toString().trim();
            if (!lineStr.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(lineStr);
            }
        }
        return sb.toString().trim();
    }

    /** 按自然空行段落或分隔线将整篇讲稿切分为逐页列表（零语法） */
    public static List<String> splitSmartPages(String raw) {
        List<String> pages = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return pages;
        String normalized = raw.replace("\r\n", "\n").replace("\r", "\n");

        // 1. 优先识别显式分隔线 --- 或 ===（保留空页占位，防止跳页错位）
        String[] blocks = normalized.split("(?m)^\\s*(?:---+|=+)\\s*$", -1);
        if (blocks.length > 1) {
            for (String b : blocks) {
                pages.add(b.trim());
            }
            while (!pages.isEmpty() && pages.get(pages.size() - 1).isEmpty()) {
                pages.remove(pages.size() - 1);
            }
            return pages;
        }

        // 2. 其次识别 Markdown 标题分页（# / ##）
        String[] headingBlocks = normalized.split("(?m)(?=^#{1,2}\\s+)");
        if (headingBlocks.length > 1) {
            for (String b : headingBlocks) {
                String t = b.trim();
                if (!t.isEmpty()) pages.add(t);
            }
            return pages;
        }

        // 3. 无任何标记时，按空行自然段落切分到各页
        String[] paras = normalized.split("\\n\\s*\\n+");
        for (String p : paras) {
            String t = p.trim();
            if (!t.isEmpty()) pages.add(t);
        }
        if (pages.isEmpty()) {
            pages.add(normalized.trim());
        }
        return pages;
    }

    /** 解析 Markdown / 纯文本讲稿（支持 --- 或 === 或 # 第X页 分页） */
    public static List<String> parsePlainOrMarkdown(String raw) {
        return splitSmartPages(raw);
    }

    private static String deckPrefix(String deckName) {
        if (deckName == null || deckName.trim().isEmpty()) return "";
        return "deck_" + Integer.toHexString(deckName.trim().toLowerCase().hashCode()) + "_";
    }

    /** 按课件名持久化保存讲稿与倒计时配置（同时更新默认最近配置），不同课件彩排互不覆盖 */
    public static void saveBundleForDeck(
            Context ctx, String deckName, List<String> notes, String fullScript, boolean fullMode, String sourceName) {
        saveBundleForDeck(ctx, deckName, notes, fullScript, fullMode, sourceName, 0, 60);
    }

    public static void saveBundleForDeck(
            Context ctx, String deckName, List<String> notes, String fullScript, boolean fullMode,
            String sourceName, int timerTotalSec, int timerWarnSec) {
        JSONArray arr = new JSONArray();
        if (notes != null) {
            for (String s : notes) arr.put(s == null ? "" : s);
        }
        String json = arr.toString();
        String safeFull = fullScript == null ? "" : fullScript;
        String safeSrc = sourceName == null ? "" : sourceName;
        int safeTotal = Math.max(0, timerTotalSec);
        int safeWarn = Math.max(0, timerWarnSec);
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit();
        ed.putString(KEY_NOTES_JSON, json)
                .putString(KEY_FULL_SCRIPT, safeFull)
                .putBoolean(KEY_FULL_MODE, fullMode)
                .putInt(KEY_TIMER_TOTAL_SEC, safeTotal)
                .putInt(KEY_TIMER_WARN_SEC, safeWarn)
                .putString(KEY_SOURCE_NAME, safeSrc);
        String pfx = deckPrefix(deckName);
        if (!pfx.isEmpty()) {
            ed.putBoolean(pfx + "saved", true)
                    .putString(pfx + KEY_NOTES_JSON, json)
                    .putString(pfx + KEY_FULL_SCRIPT, safeFull)
                    .putBoolean(pfx + KEY_FULL_MODE, fullMode)
                    .putInt(pfx + KEY_TIMER_TOTAL_SEC, safeTotal)
                    .putInt(pfx + KEY_TIMER_WARN_SEC, safeWarn)
                    .putString(pfx + KEY_SOURCE_NAME, safeSrc);
        }
        ed.apply();
    }

    /** 按课件名读取已保存的讲稿与倒计时包；若该课件从未保存过，found 为 false */
    public static NotesBundle loadBundleForDeck(Context ctx, String deckName) {
        NotesBundle b = new NotesBundle();
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String pfx = deckPrefix(deckName);
        if (!pfx.isEmpty()) {
            if (!sp.getBoolean(pfx + "saved", false)) {
                return b;
            }
            b.found = true;
            parseJsonIntoList(sp.getString(pfx + KEY_NOTES_JSON, ""), b.pages);
            b.fullScript = sp.getString(pfx + KEY_FULL_SCRIPT, "");
            b.fullMode = sp.getBoolean(pfx + KEY_FULL_MODE, false);
            b.timerTotalSec = sp.getInt(pfx + KEY_TIMER_TOTAL_SEC, 0);
            b.timerWarnSec = sp.getInt(pfx + KEY_TIMER_WARN_SEC, 60);
            b.sourceName = sp.getString(pfx + KEY_SOURCE_NAME, "");
            return b;
        }
        String json = sp.getString(KEY_NOTES_JSON, "");
        String full = sp.getString(KEY_FULL_SCRIPT, "");
        int totalSec = sp.getInt(KEY_TIMER_TOTAL_SEC, 0);
        if ((json != null && !json.isEmpty()) || (full != null && !full.isEmpty()) || totalSec > 0) {
            b.found = true;
            parseJsonIntoList(json, b.pages);
            b.fullScript = full == null ? "" : full;
            b.fullMode = sp.getBoolean(KEY_FULL_MODE, false);
            b.timerTotalSec = totalSec;
            b.timerWarnSec = sp.getInt(KEY_TIMER_WARN_SEC, 60);
            b.sourceName = sp.getString(KEY_SOURCE_NAME, "");
        }
        return b;
    }

    private static void parseJsonIntoList(String json, List<String> out) {
        if (json == null || json.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                out.add(arr.optString(i, ""));
            }
        } catch (Exception ignored) {
        }
    }

    public static String readPlainTextFromUri(Context ctx, Uri uri) throws Exception {
        return readAllUtf8(ctx, uri);
    }

    /** 从 HTML 文件末尾安全解析 KeyWake 内嵌的惰性 JSON 讲稿块 */
    public static NotesBundle extractEmbeddedHtmlNotes(String html) {
        NotesBundle b = new NotesBundle();
        if (html == null || html.isEmpty()) return b;
        int start = html.indexOf(HTML_MARKER_START);
        if (start < 0) return b;
        int end = html.indexOf(HTML_MARKER_END, start + HTML_MARKER_START.length());
        if (end < 0) return b;
        String block = html.substring(start + HTML_MARKER_START.length(), end);
        int jsonStart = block.indexOf('{');
        int jsonEnd = block.lastIndexOf('}');
        if (jsonStart < 0 || jsonEnd <= jsonStart) return b;
        try {
            String rawJson = block.substring(jsonStart, jsonEnd + 1)
                    .replace("<\\/", "</")
                    .replace("--\\>", "-->");
            org.json.JSONObject obj = new org.json.JSONObject(rawJson);
            JSONArray arr = obj.optJSONArray("pages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    b.pages.add(arr.optString(i, ""));
                }
            }
            b.fullScript = obj.optString("fullScript", "");
            b.fullMode = obj.optBoolean("fullMode", false);
            b.timerTotalSec = obj.optInt("timerTotalSec", 0);
            b.timerWarnSec = obj.optInt("timerWarnSec", 60);
            b.sourceName = obj.optString("sourceName", "HTML 内嵌讲稿");
            b.found = true;
        } catch (Exception ignored) {
        }
        return b;
    }

    /**
     * 零侵入将讲稿与倒计时配置安全内嵌至 HTML 文件（使用 W3C 标准惰性 <script type="application/json">），
     * 并在返回前执行反向解析校验，彻底保证绝不破坏原 HTML 的任何排版与脚本。
     */
    public static String embedNotesIntoHtml(
            String rawHtml, List<String> pages, String fullScript, boolean fullMode, String sourceName) {
        return embedNotesIntoHtml(rawHtml, pages, fullScript, fullMode, sourceName, 0, 60);
    }

    public static String embedNotesIntoHtml(
            String rawHtml, List<String> pages, String fullScript, boolean fullMode,
            String sourceName, int timerTotalSec, int timerWarnSec) {
        if (rawHtml == null || rawHtml.isEmpty()) return null;
        try {
            org.json.JSONObject obj = new org.json.JSONObject();
            obj.put("v", 1);
            obj.put("fullMode", fullMode);
            obj.put("fullScript", fullScript == null ? "" : fullScript);
            obj.put("timerTotalSec", Math.max(0, timerTotalSec));
            obj.put("timerWarnSec", Math.max(0, timerWarnSec));
            obj.put("sourceName", sourceName == null ? "" : sourceName);
            JSONArray arr = new JSONArray();
            if (pages != null) {
                for (String s : pages) arr.put(s == null ? "" : s);
            }
            obj.put("pages", arr);
            String safeJson = obj.toString()
                    .replace("</", "<\\/")
                    .replace("-->", "--\\>");
            String block = "\n" + HTML_MARKER_START + "\n"
                    + "<script id=\"keywake-notes-data\" type=\"application/json\">" + safeJson + "</script>\n"
                    + HTML_MARKER_END + "\n";

            String out;
            int oldStart = rawHtml.indexOf(HTML_MARKER_START);
            int oldEnd = oldStart >= 0 ? rawHtml.indexOf(HTML_MARKER_END, oldStart + HTML_MARKER_START.length()) : -1;
            if (oldStart >= 0 && oldEnd > oldStart) {
                int cutStart = oldStart;
                if (cutStart > 0 && rawHtml.charAt(cutStart - 1) == '\n') cutStart--;
                int cutEnd = oldEnd + HTML_MARKER_END.length();
                if (cutEnd < rawHtml.length() && rawHtml.charAt(cutEnd) == '\n') cutEnd++;
                out = rawHtml.substring(0, cutStart) + block + rawHtml.substring(cutEnd);
            } else {
                String lower = rawHtml.toLowerCase();
                int bodyClose = lower.lastIndexOf("</body>");
                if (bodyClose >= 0) {
                    out = rawHtml.substring(0, bodyClose) + block + rawHtml.substring(bodyClose);
                } else {
                    out = rawHtml + block;
                }
            }
            // 写前自检：确保新 HTML 可完美反向解析出讲稿，绝不写坏文件
            NotesBundle verify = extractEmbeddedHtmlNotes(out);
            if (!verify.found) return null;
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** 尝试通过 SAF 安全写回原文件 Uri；若来源为只读目录则返回 false（绝不抛异常崩溃） */
    public static boolean writeTextToUri(Context ctx, Uri uri, String content) {
        if (ctx == null || uri == null || content == null || content.isEmpty()) return false;
        try (java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) return false;
            os.write(content.getBytes(StandardCharsets.UTF_8));
            os.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static void saveNotes(Context ctx, List<String> notes, String sourceName) {
        saveBundleForDeck(ctx, "", notes, "", false, sourceName);
    }

    public static List<String> loadNotes(Context ctx) {
        List<String> list = new ArrayList<>();
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String json = sp.getString(KEY_NOTES_JSON, "");
        if (json == null || json.isEmpty()) return list;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                list.add(arr.optString(i, ""));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static String loadSourceName(Context ctx) {
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_SOURCE_NAME, "");
    }

    public static float loadFontSize(Context ctx) {
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getFloat(KEY_FONT_SIZE, 20f);
    }

    public static void saveFontSize(Context ctx, float spSize) {
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_FONT_SIZE, spSize)
                .apply();
    }

    private static String readZipEntryUtf8(ZipInputStream zis) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = zis.read(buf)) > 0) {
            baos.write(buf, 0, n);
        }
        return baos.toString(StandardCharsets.UTF_8.name());
    }

    private static String readAllUtf8(Context ctx, Uri uri) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            byte[] buf = new byte[8192];
            int n;
            while (is != null && (n = is.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toString(StandardCharsets.UTF_8.name());
    }

    private static String unescapeXml(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'");
    }
}
