package rl.play;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Optional pairwise option-delta ranker head ({@code mtg-delta-ranker-v1} JSON format,
 * produced by {@code rl/ranker/train_ranker.py}).
 *
 * <p>Enabled via {@code -Dftab.delta.ranker=<path-to-json>} (optional {@code -Dftab.delta.ranker.scale=S},
 * default 1.0). When unset, {@link #ACTIVE} is {@code null} and line scoring is unaffected.
 *
 * <p>Formula: {@code base_weight * v_base + scale * (w_first * p_first + sum_k(weight_k * eval_k(f_me)) + sum_m(optWeight(m) * opt_feat_m))},
 * where {@code f_me} is the 585-dim my-seat first-turn-end feature vector and {@code option_weights} is an optional
 * backward-compatible map of general option-level feature weights.
 */
public final class DeltaRanker {
    public static final String FORMAT = "mtg-delta-ranker-v1";

    static final DeltaRanker ACTIVE = initActive();
    static final ThreadLocal<float[]> LAST_ME_VEC = new ThreadLocal<>();
    static final ThreadLocal<boolean[]> LAST_OPT_NO_EFFECT = ThreadLocal.withInitial(() -> new boolean[1]);

    private static DeltaRanker initActive() {
        final String raw = BotConfig.CURRENT.deltaRankerPath();
        if (raw == null) { return null; }
        final String path = raw.trim();
        if (path.isEmpty() || path.equalsIgnoreCase("off") || path.equalsIgnoreCase("none")) { return null; }
        Path p = Paths.get(path);
        if (!Files.exists(p) && !p.isAbsolute()) {
            final Path alt = Paths.get("third_party", "deckbench", "services", "forge-play", "bridge").resolve(p);
            if (Files.exists(alt)) { p = alt; }
        }
        if (!Files.exists(p)) { return null; }
        try {
            final DeltaRanker r = load(p, BotConfig.CURRENT.deltaRankerScale());
            System.out.println("DELTARANKER loaded " + path + " features=" + r.features.size()
                + " opt_weights=" + r.optionWeights.size()
                + " base_w=" + r.baseWeight + " w_first=" + r.wFirst + " scale=" + r.scale);
            return r;
        } catch (IOException | RuntimeException e) {
            System.out.println("DELTARANKER failed to load " + path + ": " + e);
            return null;
        }
    }

    public static final class Feature {
        public final String name;
        public final String kind;   // "col", "linear", "prod_sum"
        public final double weight;
        public final int idx;       // col or count_idx
        public final int[] idxs;    // linear term idxs or prod_sum mean_idxs
        public final double[] coefs;// linear term coefs

        Feature(String name, String kind, double weight, int idx, int[] idxs, double[] coefs) {
            this.name = name;
            this.kind = kind;
            this.weight = weight;
            this.idx = idx;
            this.idxs = idxs;
            this.coefs = coefs;
        }

        double eval(float[] f) {
            if ("col".equals(kind)) {
                return idx >= 0 && idx < f.length ? f[idx] : 0.0;
            }
            if ("linear".equals(kind)) {
                double s = 0.0;
                for (int i = 0; i < idxs.length; i++) {
                    final int k = idxs[i];
                    if (k >= 0 && k < f.length) { s += coefs[i] * f[k]; }
                }
                return s;
            }
            if ("prod_sum".equals(kind)) {
                final double cnt = idx >= 0 && idx < f.length ? f[idx] : 0.0;
                if (cnt == 0.0) { return 0.0; }
                double s = 0.0;
                for (int k : idxs) {
                    if (k >= 0 && k < f.length) { s += f[k]; }
                }
                return cnt * s;
            }
            throw new IllegalArgumentException("Unknown delta ranker feature kind: " + kind);
        }
    }

    public final double baseWeight;
    public final double wFirst;
    public final double scale;
    public final List<Feature> features;
    public final Map<String, Double> optionWeights;

    DeltaRanker(double baseWeight, double wFirst, double scale, List<Feature> features, Map<String, Double> optionWeights) {
        this.baseWeight = baseWeight;
        this.wFirst = wFirst;
        this.scale = scale;
        this.features = features;
        this.optionWeights = Collections.unmodifiableMap(optionWeights);
    }

    public static DeltaRanker load(Path path, double scale) throws IOException {
        return fromJson(Files.readString(path, StandardCharsets.UTF_8), scale);
    }

    public static DeltaRanker fromJson(String json, double scale) {
        final JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        final String fmt = root.has("format") ? root.get("format").getAsString() : "";
        if (!FORMAT.equals(fmt)) {
            throw new IllegalArgumentException("Unsupported delta ranker format: " + fmt);
        }
        final double baseW = root.has("base_weight") ? root.get("base_weight").getAsDouble() : 1.0;
        final double wFirst = root.has("w_first") ? root.get("w_first").getAsDouble() : 0.0;
        final List<Feature> feats = new ArrayList<>();
        final JsonArray arr = root.getAsJsonArray("features");
        for (JsonElement el : arr) {
            final JsonObject o = el.getAsJsonObject();
            final String name = o.get("name").getAsString();
            final String kind = o.get("kind").getAsString();
            final double w = o.get("weight").getAsDouble();
            if ("col".equals(kind)) {
                feats.add(new Feature(name, kind, w, o.get("idx").getAsInt(), new int[0], new double[0]));
            } else if ("linear".equals(kind)) {
                final JsonArray terms = o.getAsJsonArray("terms");
                final int[] idxs = new int[terms.size()];
                final double[] coefs = new double[terms.size()];
                for (int i = 0; i < terms.size(); i++) {
                    final JsonObject t = terms.get(i).getAsJsonObject();
                    idxs[i] = t.get("idx").getAsInt();
                    coefs[i] = t.get("coef").getAsDouble();
                }
                feats.add(new Feature(name, kind, w, -1, idxs, coefs));
            } else if ("prod_sum".equals(kind)) {
                final int cntIdx = o.get("count_idx").getAsInt();
                final JsonArray mids = o.getAsJsonArray("mean_idxs");
                final int[] idxs = new int[mids.size()];
                for (int i = 0; i < mids.size(); i++) { idxs[i] = mids.get(i).getAsInt(); }
                feats.add(new Feature(name, kind, w, cntIdx, idxs, new double[0]));
            } else {
                throw new IllegalArgumentException("Unknown delta ranker feature kind: " + kind);
            }
        }
        final Map<String, Double> optW = new LinkedHashMap<>();
        if (root.has("option_weights") && root.get("option_weights").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("option_weights").entrySet()) {
                optW.put(e.getKey(), e.getValue().getAsDouble());
            }
        }
        return new DeltaRanker(baseW, wFirst, scale, feats, optW);
    }

    public boolean hasOptionWeight(String name) {
        return optionWeights.containsKey(name);
    }

    public double optWeight(String name) {
        final Double w = optionWeights.get(name);
        return w == null ? 0.0 : w;
    }

    /** Scaled additive contribution for one option-level feature {@code scale * optWeight(name) * value}. */
    public double optDelta(String name, double value) {
        return scale * optWeight(name) * value;
    }

    /** Additive delta contribution {@code w_first * p_first + sum_k(weight_k * eval_k(fMe))}. */
    public double delta(double pFirst, float[] fMe) {
        double d = wFirst * pFirst;
        if (fMe != null) {
            for (Feature f : features) { d += f.weight * f.eval(fMe); }
        }
        return d;
    }

    /** Combined option score: {@code base_weight * v_base + scale * delta(p_first, f_me)}. */
    public double score(double vBase, double pFirst, float[] fMe) {
        return baseWeight * vBase + scale * delta(pFirst, fMe);
    }

    /** Combined option score including optional option-level features. */
    public double score(double vBase, double pFirst, float[] fMe, Map<String, Double> optFeats) {
        double s = score(vBase, pFirst, fMe);
        if (optFeats != null && !optionWeights.isEmpty()) {
            for (Map.Entry<String, Double> e : optFeats.entrySet()) {
                final Double w = optionWeights.get(e.getKey());
                if (w != null && e.getValue() != null) { s += scale * w * e.getValue(); }
            }
        }
        return s;
    }
}
