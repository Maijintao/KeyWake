package com.mai.keywake;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;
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

/**
 * 零第三方依赖原生 PPTX 幻灯片解析与 16:9 精准版面还原引擎：
 * - 解析 ppt/presentation.xml 真实页序与画幅 EMU 尺寸；
 * - 解析每页 slideN.xml 的背景色、文本框绝对定位/字号/颜色/加粗/对齐、嵌入式图片（base64）与表格；
 * - 为每一页生成自包含 16:9 等比自适应 HTML，在主屏预览与独立 2K/3K 副屏上 1:1 高清渲染；
 * - 同步自动提取全部演讲者备注，实现“打开一个 .pptx = 左画面 + 右逐页讲稿”一步到位！
 */
public final class PptxSlideParser {

    public static final class DeckData {
        public final List<String> slideHtmlPages = new ArrayList<>();
        public final List<String> notes = new ArrayList<>();
        public int slideCount = 0;
    }

    private static final Pattern SLD_SZ = Pattern.compile("<p:sldSz\\b[^>]*cx=\"(\\d+)\"[^>]*cy=\"(\\d+)\"");
    private static final Pattern SLD_ID = Pattern.compile("<p:sldId\\b[^>]*r:id=\"([^\"]+)\"");
    private static final Pattern REL_ENTRY = Pattern.compile("<Relationship\\b[^>]*Id=\"([^\"]+)\"[^>]*Target=\"([^\"]+)\"");
    private static final Pattern SHAPE_BLOCK = Pattern.compile("<p:sp\\b[^>]*>(.*?)</p:sp>", Pattern.DOTALL);
    private static final Pattern PIC_BLOCK = Pattern.compile("<p:pic\\b[^>]*>(.*?)</p:pic>", Pattern.DOTALL);
    private static final Pattern GFRAME_BLOCK = Pattern.compile("<p:graphicFrame\\b[^>]*>(.*?)</p:graphicFrame>", Pattern.DOTALL);
    private static final Pattern BG_BLOCK = Pattern.compile("<p:bg\\b[^>]*>(.*?)</p:bg>", Pattern.DOTALL);
    private static final Pattern OFF_PAT = Pattern.compile("<a:off\\b[^>]*x=\"(-?\\d+)\"[^>]*y=\"(-?\\d+)\"");
    private static final Pattern EXT_PAT = Pattern.compile("<a:ext\\b[^>]*cx=\"(\\d+)\"[^>]*cy=\"(\\d+)\"");
    private static final Pattern SRGB_PAT = Pattern.compile("<a:srgbClr\\b[^>]*val=\"([0-9A-Fa-f]{6})\"");
    private static final Pattern BLIP_EMBED = Pattern.compile("r:embed=\"([^\"]+)\"");
    private static final Pattern PARA_PAT = Pattern.compile("<a:p\\b[^>]*>(.*?)</a:p>", Pattern.DOTALL);
    private static final Pattern PPR_ALGN = Pattern.compile("<a:pPr\\b[^>]*algn=\"([^\"]+)\"");
    private static final Pattern RUN_PAT = Pattern.compile("<a:r\\b[^>]*>(.*?)</a:r>", Pattern.DOTALL);
    private static final Pattern TEXT_PAT = Pattern.compile("<a:t\\b[^>]*>(.*?)</a:t>", Pattern.DOTALL);
    private static final Pattern RPR_SZ = Pattern.compile("<a:rPr\\b[^>]*sz=\"(\\d+)\"");
    private static final Pattern RPR_BOLD = Pattern.compile("<a:rPr\\b[^>]*b=\"1\"");
    private static final Pattern RPR_ITALIC = Pattern.compile("<a:rPr\\b[^>]*i=\"1\"");
    private static final Pattern RPR_BLOCK = Pattern.compile("<a:rPr\\b[^>]*>(.*?)</a:rPr>", Pattern.DOTALL);
    private static final Pattern SPPR_BLOCK = Pattern.compile("<p:spPr\\b[^>]*>(.*?)</p:spPr>", Pattern.DOTALL);
    private static final Pattern SOLID_FILL = Pattern.compile("<a:solidFill\\b[^>]*>(.*?)</a:solidFill>", Pattern.DOTALL);
    private static final Pattern TBL_ROW = Pattern.compile("<a:tr\\b[^>]*>(.*?)</a:tr>", Pattern.DOTALL);
    private static final Pattern TBL_CELL = Pattern.compile("<a:tc\\b[^>]*>(.*?)</a:tc>", Pattern.DOTALL);

    private PptxSlideParser() {}

    public static DeckData parse(Context ctx, Uri uri) throws Exception {
        String presentationXml = "";
        String presRelsXml = "";
        Map<String, String> slideXmlMap = new HashMap<>();
        Map<String, String> slideRelsMap = new HashMap<>();
        Map<String, byte[]> mediaMap = new HashMap<>();

        try (InputStream is = ctx.getContentResolver().openInputStream(uri);
             ZipInputStream zis = new ZipInputStream(is)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if ("ppt/presentation.xml".equals(name)) {
                    presentationXml = readEntryUtf8(zis);
                } else if ("ppt/_rels/presentation.xml.rels".equals(name)) {
                    presRelsXml = readEntryUtf8(zis);
                } else if (name.startsWith("ppt/slides/slide") && name.endsWith(".xml")) {
                    slideXmlMap.put(name, readEntryUtf8(zis));
                } else if (name.startsWith("ppt/slides/_rels/slide") && name.endsWith(".xml.rels")) {
                    slideRelsMap.put(name, readEntryUtf8(zis));
                } else if (name.startsWith("ppt/media/")) {
                    mediaMap.put(name, readEntryBytes(zis));
                }
                zis.closeEntry();
            }
        }

        // 画幅尺寸（默认 16:9: 12192000 x 6858000 EMU）
        long slideCx = 12192000L;
        long slideCy = 6858000L;
        Matcher szM = SLD_SZ.matcher(presentationXml);
        if (szM.find()) {
            try {
                slideCx = Math.max(1000000L, Long.parseLong(szM.group(1)));
                slideCy = Math.max(1000000L, Long.parseLong(szM.group(2)));
            } catch (Exception ignored) {}
        }

        // 解析幻灯片真实顺序
        Map<String, String> presRels = parseRels(presRelsXml);
        List<String> orderedSlidePaths = new ArrayList<>();
        Matcher idM = SLD_ID.matcher(presentationXml);
        while (idM.find()) {
            String rid = idM.group(1);
            String target = presRels.get(rid);
            if (target != null) {
                String full = target.startsWith("ppt/") ? target : ("ppt/" + target.replaceFirst("^/+", ""));
                if (slideXmlMap.containsKey(full)) {
                    orderedSlidePaths.add(full);
                }
            }
        }
        // 兜底：若 presentation.xml 未解析出页序，按 slideN 数字排序
        if (orderedSlidePaths.isEmpty()) {
            Map<Integer, String> byNum = new TreeMap<>();
            for (String k : slideXmlMap.keySet()) {
                try {
                    int n = Integer.parseInt(k.replace("ppt/slides/slide", "").replace(".xml", ""));
                    byNum.put(n, k);
                } catch (Exception ignored) {}
            }
            orderedSlidePaths.addAll(byNum.values());
        }

        DeckData out = new DeckData();
        for (int i = 0; i < orderedSlidePaths.size(); i++) {
            String path = orderedSlidePaths.get(i);
            String xml = slideXmlMap.get(path);
            String fileName = path.substring(path.lastIndexOf('/') + 1);
            String relXml = slideRelsMap.get("ppt/slides/_rels/" + fileName + ".rels");
            Map<String, String> rels = parseRels(relXml);
            out.slideHtmlPages.add(renderSlideToHtml(xml, rels, mediaMap, slideCx, slideCy, i + 1, orderedSlidePaths.size()));
        }
        out.slideCount = out.slideHtmlPages.size();

        // 同步提取每一页的演讲者备注
        try {
            out.notes.addAll(PresenterNotesParser.parsePptxNotes(ctx, uri));
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String renderSlideToHtml(
            String xml,
            Map<String, String> rels,
            Map<String, byte[]> mediaMap,
            long slideCx,
            long slideCy,
            int pageNo,
            int totalPages) {

        double slideWidthPt = slideCx / 12700.0;
        double aspectPct = (slideCy * 100.0) / slideCx;

        // 1. 背景色或背景图
        String bgCss = "#FFFFFF";
        String bgImgStyle = "";
        Matcher bgM = BG_BLOCK.matcher(xml);
        if (bgM.find()) {
            String bgXml = bgM.group(1);
            Matcher cm = SRGB_PAT.matcher(bgXml);
            if (cm.find()) {
                bgCss = "#" + cm.group(1);
            }
            Matcher bm = BLIP_EMBED.matcher(bgXml);
            if (bm.find()) {
                String dataUri = resolveMediaDataUri(rels.get(bm.group(1)), mediaMap);
                if (!dataUri.isEmpty()) {
                    bgImgStyle = "background-image:url('" + dataUri + "');background-size:cover;background-position:center;";
                }
            }
        }
        boolean darkBg = isDarkHexColor(bgCss);
        String defaultTextColor = darkBg ? "#F5F7FA" : "#181A20";

        StringBuilder elements = new StringBuilder();

        // 2. 图片元素 (<p:pic>)
        Matcher picM = PIC_BLOCK.matcher(xml);
        while (picM.find()) {
            String block = picM.group(1);
            double[] rect = parseRectPct(block, slideCx, slideCy);
            Matcher bm = BLIP_EMBED.matcher(block);
            if (rect != null && bm.find()) {
                String dataUri = resolveMediaDataUri(rels.get(bm.group(1)), mediaMap);
                if (!dataUri.isEmpty()) {
                    elements.append(String.format(
                            "<img src=\"%s\" style=\"position:absolute;left:%.3f%%;top:%.3f%%;width:%.3f%%;height:%.3f%%;object-fit:contain;pointer-events:none;\" />",
                            dataUri, rect[0], rect[1], rect[2], rect[3]));
                }
            }
        }

        // 3. 形状与文本框 (<p:sp>)
        int fallbackIdx = 0;
        Matcher spM = SHAPE_BLOCK.matcher(xml);
        while (spM.find()) {
            String block = spM.group(1);
            double[] rect = parseRectPct(block, slideCx, slideCy);
            String boxBg = "";
            Matcher spPrM = SPPR_BLOCK.matcher(block);
            if (spPrM.find()) {
                Matcher sfM = SOLID_FILL.matcher(spPrM.group(1));
                if (sfM.find()) {
                    Matcher cM = SRGB_PAT.matcher(sfM.group(1));
                    if (cM.find()) {
                        boxBg = "#" + cM.group(1);
                    }
                }
            }

            boolean isTitle = block.contains("type=\"title\"") || block.contains("type=\"ctrTitle\"");
            boolean isSub = block.contains("type=\"subTitle\"");
            String textHtml = buildParagraphsHtml(block, slideWidthPt,
                    boxBg.isEmpty() ? defaultTextColor : (isDarkHexColor(boxBg) ? "#FFFFFF" : "#181A20"),
                    isTitle ? 34.0 : (isSub ? 22.0 : 18.0));

            if (textHtml.isEmpty() && boxBg.isEmpty()) continue;

            if (rect == null) {
                // 母版占位符未写显式坐标时的优雅兜底排版
                if (isTitle) {
                    rect = new double[]{6.0, 6.0, 88.0, 14.0};
                } else if (isSub) {
                    rect = new double[]{8.0, 22.0, 84.0, 12.0};
                } else {
                    double top = Math.min(76.0, 22.0 + fallbackIdx * 16.0);
                    rect = new double[]{7.0, top, 86.0, 66.0};
                    fallbackIdx++;
                }
            }

            String bgStyle = boxBg.isEmpty() ? "" : ("background:" + boxBg + ";border-radius:0.6vw;");
            elements.append(String.format(
                    "<div style=\"position:absolute;left:%.3f%%;top:%.3f%%;width:%.3f%%;height:%.3f%%;%spadding:0.4vw 0.6vw;overflow:hidden;box-sizing:border-box;display:flex;flex-direction:column;justify-content:%s;\">%s</div>",
                    rect[0], rect[1], rect[2], rect[3], bgStyle,
                    isTitle ? "center" : "flex-start",
                    textHtml));
        }

        // 4. 表格 (<p:graphicFrame> 内 <a:tbl>)
        Matcher gfM = GFRAME_BLOCK.matcher(xml);
        while (gfM.find()) {
            String block = gfM.group(1);
            if (!block.contains("<a:tbl")) continue;
            double[] rect = parseRectPct(block, slideCx, slideCy);
            if (rect == null) rect = new double[]{6.0, 22.0, 88.0, 66.0};
            StringBuilder tbl = new StringBuilder();
            tbl.append("<table style=\"width:100%;height:100%;border-collapse:collapse;font-size:1.5vw;color:")
                    .append(defaultTextColor).append(";\">");
            Matcher rowM = TBL_ROW.matcher(block);
            int rowIdx = 0;
            while (rowM.find()) {
                tbl.append("<tr>");
                Matcher cellM = TBL_CELL.matcher(rowM.group(1));
                while (cellM.find()) {
                    String cellText = extractPlainText(cellM.group(1));
                    String cellBg = rowIdx == 0 ? "rgba(128,128,128,0.22)" : "rgba(128,128,128,0.06)";
                    tbl.append("<td style=\"border:1px solid rgba(128,128,128,0.35);padding:0.5vw;background:")
                            .append(cellBg).append(";\">").append(escapeHtml(cellText)).append("</td>");
                }
                tbl.append("</tr>");
                rowIdx++;
            }
            tbl.append("</table>");
            elements.append(String.format(
                    "<div style=\"position:absolute;left:%.3f%%;top:%.3f%%;width:%.3f%%;height:%.3f%%;overflow:hidden;\">%s</div>",
                    rect[0], rect[1], rect[2], rect[3], tbl));
        }

        if (elements.length() == 0) {
            elements.append("<div style=\"position:absolute;inset:0;display:flex;align-items:center;justify-content:center;font-size:2.4vw;color:#888;\">第 ")
                    .append(pageNo).append(" / ").append(totalPages).append(" 页</div>");
        }

        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,maximum-scale=1\"/>"
                + "<style>"
                + "*{box-sizing:border-box;margin:0;padding:0;}"
                + "html,body{width:100vw;height:100vh;background:#000;overflow:hidden;display:flex;align-items:center;justify-content:center;"
                + "font-family:-apple-system,'PingFang SC','Microsoft YaHei','Noto Sans CJK SC',sans-serif;}"
                + ".slide{position:relative;width:100vw;height:" + String.format("%.3f", aspectPct) + "vw;max-height:100vh;"
                + "max-width:" + String.format("%.3f", 10000.0 / aspectPct) + "vh;"
                + "background:" + bgCss + ";" + bgImgStyle + "overflow:hidden;}"
                + "p{margin:0 0 0.55vw 0;line-height:1.36;word-break:break-word;}"
                + "</style></head><body><div class=\"slide\">" + elements + "</div></body></html>";
    }

    private static String buildParagraphsHtml(String shapeXml, double slideWidthPt, String defaultColor, double defaultPt) {
        StringBuilder sb = new StringBuilder();
        Matcher pm = PARA_PAT.matcher(shapeXml);
        while (pm.find()) {
            String pXml = pm.group(1);
            String align = "left";
            Matcher am = PPR_ALGN.matcher(pXml);
            if (am.find()) {
                String a = am.group(1);
                if ("ctr".equals(a)) align = "center";
                else if ("r".equals(a)) align = "right";
            }
            boolean hasBullet = pXml.contains("<a:buChar") || pXml.contains("<a:buAutoNum");

            StringBuilder runs = new StringBuilder();
            Matcher rm = RUN_PAT.matcher(pXml);
            while (rm.find()) {
                String rXml = rm.group(1);
                Matcher tm = TEXT_PAT.matcher(rXml);
                if (!tm.find()) continue;
                String txt = unescapeXml(tm.group(1));
                if (txt.isEmpty()) continue;

                double pt = defaultPt;
                Matcher szM = RPR_SZ.matcher(rXml);
                if (szM.find()) {
                    try { pt = Integer.parseInt(szM.group(1)) / 100.0; } catch (Exception ignored) {}
                }
                double vw = Math.max(1.1, Math.min(7.5, (pt / Math.max(400.0, slideWidthPt)) * 100.0));
                boolean bold = RPR_BOLD.matcher(rXml).find();
                boolean italic = RPR_ITALIC.matcher(rXml).find();
                String color = defaultColor;
                Matcher rprM = RPR_BLOCK.matcher(rXml);
                if (rprM.find()) {
                    Matcher cm = SRGB_PAT.matcher(rprM.group(1));
                    if (cm.find()) color = "#" + cm.group(1);
                }
                runs.append("<span style=\"font-size:").append(String.format("%.2fvw", vw))
                        .append(";color:").append(color)
                        .append(bold ? ";font-weight:700" : "")
                        .append(italic ? ";font-style:italic" : "")
                        .append(";\">").append(escapeHtml(txt)).append("</span>");
            }
            if (runs.length() > 0) {
                sb.append("<p style=\"text-align:").append(align).append(";\">");
                if (hasBullet) {
                    sb.append("<span style=\"color:").append(defaultColor).append(";font-size:1.6vw;\">• </span>");
                }
                sb.append(runs).append("</p>");
            }
        }
        return sb.toString();
    }

    private static double[] parseRectPct(String xml, long slideCx, long slideCy) {
        Matcher om = OFF_PAT.matcher(xml);
        Matcher em = EXT_PAT.matcher(xml);
        if (!om.find() || !em.find()) return null;
        try {
            long x = Long.parseLong(om.group(1));
            long y = Long.parseLong(om.group(2));
            long cx = Long.parseLong(em.group(1));
            long cy = Long.parseLong(em.group(2));
            if (cx <= 0 || cy <= 0) return null;
            return new double[]{
                    (x * 100.0) / slideCx,
                    (y * 100.0) / slideCy,
                    (cx * 100.0) / slideCx,
                    (cy * 100.0) / slideCy
            };
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> parseRels(String relXml) {
        Map<String, String> map = new HashMap<>();
        if (relXml == null || relXml.isEmpty()) return map;
        Matcher m = REL_ENTRY.matcher(relXml);
        while (m.find()) {
            map.put(m.group(1), m.group(2));
        }
        return map;
    }

    private static String resolveMediaDataUri(String relTarget, Map<String, byte[]> mediaMap) {
        if (relTarget == null || relTarget.isEmpty()) return "";
        String norm = relTarget.replace("../", "ppt/");
        if (!norm.startsWith("ppt/")) norm = "ppt/slides/" + norm;
        byte[] data = mediaMap.get(norm);
        if (data == null || data.length == 0 || data.length > 4 * 1024 * 1024) return "";
        String lower = norm.toLowerCase();
        String mime = lower.endsWith(".png") ? "image/png"
                : (lower.endsWith(".gif") ? "image/gif"
                : (lower.endsWith(".webp") ? "image/webp" : "image/jpeg"));
        return "data:" + mime + ";base64," + Base64.encodeToString(data, Base64.NO_WRAP);
    }

    private static boolean isDarkHexColor(String hex) {
        if (hex == null || hex.length() < 7 || !hex.startsWith("#")) return false;
        try {
            int r = Integer.parseInt(hex.substring(1, 3), 16);
            int g = Integer.parseInt(hex.substring(3, 5), 16);
            int b = Integer.parseInt(hex.substring(5, 7), 16);
            return (0.299 * r + 0.587 * g + 0.114 * b) < 120.0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractPlainText(String xml) {
        StringBuilder sb = new StringBuilder();
        Matcher tm = TEXT_PAT.matcher(xml);
        while (tm.find()) sb.append(unescapeXml(tm.group(1)));
        return sb.toString().trim();
    }

    private static String readEntryUtf8(ZipInputStream zis) throws Exception {
        return new String(readEntryBytes(zis), StandardCharsets.UTF_8);
    }

    private static byte[] readEntryBytes(ZipInputStream zis) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = zis.read(buf)) > 0) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    private static String unescapeXml(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'");
    }

    private static String escapeHtml(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
