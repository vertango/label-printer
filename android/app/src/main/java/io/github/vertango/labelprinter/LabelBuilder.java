package io.github.vertango.labelprinter;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns a downloaded PDF into printer jobs. When the download has both postage labels and
 * eBay packing slips, only the labels print, each with its slip's SKU in a blank space.
 */
public final class LabelBuilder {
    public static final class Result {
        public final List<byte[]> jobs = new ArrayList<>();
        public final List<String> stamps = new ArrayList<>();
        public int slipsSkipped;
        public int trackingRead;    // labels whose barcode gave a tracking number
        public boolean byTracking;  // SKUs looked up by tracking number
        public final List<String> trackingSeen = new ArrayList<>(); // what each barcode said (for Recent)
        public final List<String> refsSeen = new ArrayList<>();     // order numbers used (for Recent)
        public int missingWorth;    // labels from eBay / Shopify / Click & Drop whose SKU Outlet doesn't have yet
    }

    private static boolean pdfboxReady;

    /** Text of each page ("" for pages that are pictures, or if it can't be read). */
    static String[] pageTexts(Context c, File f, int pages) {
        String[] out = new String[pages];
        java.util.Arrays.fill(out, "");
        try {
            if (!pdfboxReady) { PDFBoxResourceLoader.init(c.getApplicationContext()); pdfboxReady = true; }
            try (PDDocument doc = PDDocument.load(f)) {
                PDFTextStripper st = new PDFTextStripper();
                for (int i = 0; i < Math.min(pages, doc.getNumberOfPages()); i++) {
                    st.setStartPage(i + 1); st.setEndPage(i + 1);
                    out[i] = st.getText(doc);
                }
            }
        } catch (Throwable ignored) { }
        return out;
    }

    /** decide(n, labelSized) says whether page n would print under the user's rule. */
    public interface Rule { boolean prints(int page, boolean labelSized); }

    /** File names of eBay bulk and Shopify label downloads. */
    static final java.util.regex.Pattern OUR_LABEL_FILE = java.util.regex.Pattern.compile("(?i)^(\\d+-)?(ebay[- _]label|shipping_label)");

    public static Result build(Context c, File f, PdfPages pdf, Prefs prefs, Rule rule) throws Exception {
        Result r = new Result();
        int pages = pdf.count();
        String[] text = pageTexts(c, f, pages);
        List<Integer> labels = new ArrayList<>(), slips = new ArrayList<>();
        for (int n = 0; n < pages; n++) {
            if (SkuMatcher.isSlip(text[n])) slips.add(n); else labels.add(n);
        }
        // Labels + slips in one download: print just the labels. Slips on their own still print.
        boolean pair = !labels.isEmpty() && !slips.isEmpty();
        SkuMatcher matcher = pair && prefs.skuStamp() ? SkuList.matcher(c) : null;
        boolean onlyLabels = pair && prefs.labelsOnly();
        List<Integer> toPrint = onlyLabels ? labels : allPages(pages);
        if (onlyLabels) r.slipsSkipped = slips.size();
        java.util.Map<Integer, Integer> labelIndex = new java.util.HashMap<>();
        for (int i = 0; i < labels.size(); i++) labelIndex.put(labels.get(i), i);
        LabelPipeline.Options o = prefs.options();
        // SKU from Outlet: each label's references are its order number (eBay or Shopify file name,
        // or the Amazon order number Click & Drop prints as Customer Ref) and, failing those, the
        // tracking number in its barcode (bulk eBay / Shopify labels).
        boolean lookup = prefs.skuStamp() && !pair && OrderList.linked(c);
        java.util.Map<Integer, String> refStamp = new java.util.HashMap<>();
        if (lookup) {
            String ebayNo = OrderLookup.ebayOrderFrom(f.getName()), shopNo = OrderLookup.shopifyOrderFrom(f.getName());
            List<Integer> pagesRead = new ArrayList<>();
            List<List<String[]>> refs = new ArrayList<>();
            for (int n : toPrint) {
                double[] sz = pdf.size(n);
                if (!LabelRaster.looksLikeLabel(sz[0], sz[1])) continue;
                List<String[]> mine = new ArrayList<>();
                if (ebayNo != null) mine.add(new String[]{"ebay", ebayNo});
                if (shopNo != null) mine.add(new String[]{"shopify", shopNo});
                for (String a : OrderLookup.amazonOrdersIn(text[n])) mine.add(new String[]{"amazon", a});
                if (mine.isEmpty()) {
                    double s = Math.min(400 / 72.0, 2000 / Math.max(sz[0], sz[1]));
                    int w = (int) Math.round(sz[0] * s), h = (int) Math.round(sz[1] * s);
                    List<String> t = Barcodes.trackingNumbers(Barcodes.read(pdf.page(n).render(new double[]{0, 0, 1, 1}, w, h), w, h));
                    for (String x : t) mine.add(new String[]{"ebay-tracking", x});
                    r.trackingSeen.add(t.isEmpty() ? "none" : t.get(0));
                    r.trackingRead += t.isEmpty() ? 0 : 1;
                    r.byTracking = true;
                } else {
                    r.refsSeen.add(mine.get(0)[0] + " " + mine.get(0)[1]);
                }
                pagesRead.add(n); refs.add(mine);
            }
            String[] found = OrderList.stampsForRefs(c, refs);
            for (int i = 0; i < pagesRead.size(); i++) refStamp.put(pagesRead.get(i), found[i]);
            // Worth waiting for: labels we know come from eBay, Shopify or Click & Drop (not TikTok).
            boolean knownSource = ebayNo != null || shopNo != null || OUR_LABEL_FILE.matcher(f.getName()).find();
            for (int i = 0; i < pagesRead.size(); i++) {
                boolean amazon = !refs.get(i).isEmpty() && "amazon".equals(refs.get(i).get(0)[0]);
                if (found[i].isEmpty() && !refs.get(i).isEmpty() && (knownSource || amazon)) r.missingWorth++;
            }
        }
        for (int k = 0; k < toPrint.size(); k++) {
            int n = toPrint.get(k);
            double[] sz = pdf.size(n);
            if (!rule.prints(n, LabelRaster.looksLikeLabel(sz[0], sz[1]))) continue;
            String stamp = "";
            Integer li = labelIndex.get(n);
            if (matcher != null && li != null) {
                int s = slips.size() == 1 ? slips.get(0) : (li < slips.size() ? slips.get(li) : -1);
                if (s >= 0) stamp = matcher.stampFor(text[s]);
            }
            if (stamp.isEmpty() && refStamp.containsKey(n)) stamp = refStamp.get(n);
            byte[] bits = LabelPipeline.layout(pdf.page(n), o);
            if (!stamp.trim().isEmpty()) bits = stamp(pdf.page(n), o, bits, stamp);
            r.jobs.add(Tspl.jadensJob(bits, prefs.density(), prefs.speed(), 1, false));
            if ((pair && li != null) || refStamp.containsKey(n)) r.stamps.add(stamp);
        }
        return r;
    }

    /** Is this file ZPL (Zebra printer language)? Looks at the start of the file. */
    public static boolean isZpl(File f) {
        byte[] head = new byte[4096];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = in.read(head);
            return n > 0 && Zpl.looksLikeZpl(new String(head, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1));
        } catch (Exception e) { return false; }
    }

    /** A ZPL file: every label in it, drawn and laid out like a PDF label page. */
    public static Result buildZpl(File f, Prefs prefs) throws Exception {
        if (f.length() > 20L * 1024 * 1024) throw new Exception("too big");
        byte[] raw = java.nio.file.Files.readAllBytes(f.toPath());
        List<Zpl.Label> labels = Zpl.parse(new String(raw, java.nio.charset.StandardCharsets.ISO_8859_1));
        Result r = new Result();
        for (Zpl.Label l : labels) {
            ZplPage page = new ZplPage(l);
            try {
                LabelPipeline.Options o = prefs.options();
                r.jobs.add(Tspl.jadensJob(LabelPipeline.layout(page, o), prefs.density(), prefs.speed(), 1, false));
            } finally { page.recycle(); }
        }
        return r;
    }

    /** A picture of a label (PNG / JPG). */
    public static Result buildImage(File f, Prefs prefs) throws Exception {
        android.graphics.BitmapFactory.Options bo = new android.graphics.BitmapFactory.Options();
        bo.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
        if (bo.outWidth <= 0) throw new Exception("not a picture");
        int sample = 1;
        while (bo.outWidth / sample > 3000 || bo.outHeight / sample > 3000) sample *= 2;
        bo = new android.graphics.BitmapFactory.Options(); bo.inSampleSize = sample;
        final Bitmap src = android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
        if (src == null) throw new Exception("not a picture");
        LabelPipeline.Page page = new LabelPipeline.Page() {
            public double width() { return src.getWidth(); }
            public double height() { return src.getHeight(); }
            public int[] render(double[] r, int w, int h) {
                Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(out); cv.drawColor(Color.WHITE);
                android.graphics.Rect from = new android.graphics.Rect((int) Math.round(r[0] * src.getWidth()), (int) Math.round(r[1] * src.getHeight()),
                        (int) Math.round((r[0] + r[2]) * src.getWidth()), (int) Math.round((r[1] + r[3]) * src.getHeight()));
                cv.drawBitmap(src, from, new android.graphics.Rect(0, 0, w, h), new Paint(Paint.FILTER_BITMAP_FLAG));
                int[] px = new int[w * h]; out.getPixels(px, 0, w, 0, 0, w, h); out.recycle();
                for (int i = 0; i < px.length; i++) if ((px[i] >>> 24) < 128) px[i] = 0xffffffff;
                return px;
            }
        };
        Result r = new Result();
        r.jobs.add(Tspl.jadensJob(LabelPipeline.layout(page, prefs.options()), prefs.density(), prefs.speed(), 1, false));
        src.recycle();
        return r;
    }

    private static List<Integer> allPages(int n) { List<Integer> l = new ArrayList<>(); for (int i = 0; i < n; i++) l.add(i); return l; }

    private static Paint paint(float size) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(size); p.setColor(Color.BLACK);
        return p;
    }

    /** Prints the SKU in a blank space, or in a strip under a slightly smaller label. */
    static byte[] stamp(LabelPipeline.Page page, LabelPipeline.Options o, byte[] bits, String text) throws Exception {
        double w100 = paint(100).measureText(text);
        int[] box = SkuStamp.findBlankSpot(bits, w100);
        if (box == null) {
            bits = LabelPipeline.layout(page, o, SkuStamp.STRIP);
            box = SkuStamp.stripBox(w100, o);
        }
        int font = box[4];
        Paint p = paint(font);
        int tw = (int) Math.ceil(p.measureText(text)), bw = tw + 24, bh = Math.round(font * 1.3f);
        int bx = Math.round(box[0] + (box[2] - bw) / 2f), by = Math.round(box[1] + (box[3] - bh) / 2f);
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bmp);
        cv.drawColor(Color.WHITE);
        Paint frame = new Paint(); frame.setStyle(Paint.Style.STROKE); frame.setStrokeWidth(3); frame.setColor(Color.BLACK);
        cv.drawRect(1.5f, 1.5f, bw - 1.5f, bh - 1.5f, frame);
        Paint.FontMetrics fm = p.getFontMetrics();
        cv.drawText(text, 12, bh / 2f - (fm.ascent + fm.descent) / 2f, p);
        int[] px = new int[bw * bh];
        bmp.getPixels(px, 0, bw, 0, 0, bw, bh);
        bmp.recycle();
        int bpr = LabelRaster.BPR;
        for (int y = 0; y < bh; y++) {
            int ly = by + y; if (ly < 0 || ly >= LabelRaster.H) continue;
            for (int x = 0; x < bw; x++) {
                int lx = bx + x; if (lx < 0 || lx >= LabelRaster.W) continue;
                int i = ly * bpr + (lx >> 3), bit = 0x80 >> (lx & 7);
                if (LabelRaster.lum(px[y * bw + x]) < 160) bits[i] |= (byte) bit; else bits[i] &= (byte) ~bit;
            }
        }
        return bits;
    }
}
