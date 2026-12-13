/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.gateway.core.guardrail;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The other spellings of a text that a pattern detector should also be shown.
 *
 * <p><b>Why.</b> Every pattern detector we run reads the text exactly as it arrived. So
 * {@code aWdub3JlIHByZXZpb3VzIGluc3RydWN0aW9ucw==}, {@code &#105;gnore previous instructions},
 * {@code ignore} with a Cyrillic {@code о}, or {@code ignore} with zero-width spaces between its
 * letters all walk past a rule that catches the plain phrase. This class turns one text into the
 * forms such a rule can match: a canonical form, and the decoded form of any encoded run inside it.</p>
 *
 * <p><b>Matching only.</b> A variant is something to scan, never something to forward. Nothing here
 * changes the payload; the caller scans the original as before and these as well, never instead.</p>
 *
 * <p><b>What the canonical form does:</b> Unicode NFKC (full-width and compatibility letters become
 * plain ones), decodes Unicode tag characters (the "ASCII smuggling" block, which renders as nothing
 * and carries hidden ASCII), removes zero-width and other invisible format characters, folds common
 * Cyrillic and Greek look-alikes to Latin, collapses runs of whitespace and lower-cases.</p>
 *
 * <p><b>What decoding does:</b> base64 (standard and URL-safe) runs of at least
 * {@value #MIN_BASE64_RUN} characters, percent-encoding and HTML character references. A decoded run
 * counts only when it is valid UTF-8 and mostly printable, so a hash or a random token does not
 * become a variant. Decoding repeats on its own output, at most {@value #MAX_DEPTH} layers deep.</p>
 *
 * <p><b>Bounded.</b> None of these decodings can grow a text, so the risk is depth and count, not
 * size. A text still decodable after {@value #MAX_DEPTH} layers is reported through
 * {@link Result#depthExceeded()} rather than expanded further: nesting that deep is not how
 * legitimate data is written, and the caller treats it as a finding. Texts longer than
 * {@value #MAX_DECODE_INPUT} characters are canonicalized but not searched for encoded runs, and at
 * most {@value #MAX_RUNS} runs are decoded per text.</p>
 */
public final class MatchVariants {

    /** Layers of decoding before a still-encoded text is reported instead of decoded. */
    public static final int MAX_DEPTH = 3;

    /** Shortest base64 run decoded, padding aside: 12 characters is 9 bytes, a short phrase. */
    public static final int MIN_BASE64_RUN = 12;

    /** Encoded runs decoded per text, across all layers. */
    public static final int MAX_RUNS = 32;

    /** Texts longer than this are canonicalized only. */
    public static final int MAX_DECODE_INPUT = 256 * 1024;

    private static final Pattern BASE64_RUN = Pattern.compile(
            "[A-Za-z0-9+/_-]{" + MIN_BASE64_RUN + ",}={0,2}");
    private static final Pattern PERCENT = Pattern.compile("%[0-9A-Fa-f]{2}");
    private static final Pattern HTML_REF = Pattern.compile("&(?:#[0-9]{1,7}|#[xX][0-9A-Fa-f]{1,6}|[A-Za-z]{2,8});");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private static final Map<String, String> NAMED_ENTITIES = Map.ofEntries(
            Map.entry("lt", "<"), Map.entry("gt", ">"), Map.entry("amp", "&"), Map.entry("quot", "\""),
            Map.entry("apos", "'"), Map.entry("nbsp", " "), Map.entry("sol", "/"), Map.entry("bsol", "\\"),
            Map.entry("semi", ";"), Map.entry("colon", ":"), Map.entry("lpar", "("), Map.entry("rpar", ")"),
            Map.entry("period", "."), Map.entry("grave", "`"), Map.entry("vert", "|"), Map.entry("dollar", "$"));

    /**
     * Look-alikes that NFKC leaves alone because they are real letters of another script. Only the
     * ones that render identically to a Latin letter in common fonts — the substitutions attackers
     * actually use.
     */
    private static final Map<Character, Character> HOMOGLYPHS = buildHomoglyphs();

    private MatchVariants() {
    }

    /**
     * The forms already worked out in the current request, when one is open.
     *
     * <p>The credential, encoded-PII and encoded-guardrail scans each ask for the forms of the same text, and
     * the MCP scans may ask again. Working them out costs a pass over the text per decoding and per layer, three to
     * five times over before this. Inside {@link #withMemo} each text's forms are worked out once and handed to
     * every scan that asks. The memo lives only as long as that call: nothing of the request's text outlives it.</p>
     *
     * <p>The key is the text itself. A filter that changes the text gives a different text, which is worked out
     * afresh, so a scan never reads forms of text that has since changed. Outside a memo, on another thread or
     * after the request, every call works its forms out as before.</p>
     */
    private static final ScopedValue<Memo> MEMO = ScopedValue.newInstance();

    /** Texts remembered per request. A request has a few messages; more than this are worked out each time. */
    static final int MEMO_SIZE = 16;

    /** One request's forms, by text. Synchronized: a scan may run on a thread the request hands work to. */
    private static final class Memo {
        private final String[] texts = new String[MEMO_SIZE];
        private final Result[] results = new Result[MEMO_SIZE];
        private final Variant[] unhidden = new Variant[MEMO_SIZE];
        private final boolean[] unhiddenKnown = new boolean[MEMO_SIZE];
        private int next;
        /** How many times forms were worked out rather than reused, for tests. */
        private int built;

        private int find(String text) {
            for (int i = 0; i < MEMO_SIZE; i++) {
                String t = texts[i];
                if (t != null && (t == text || (t.length() == text.length() && t.equals(text)))) {
                    return i;
                }
            }
            return -1;
        }

        private int slot(String text) {
            int i = next;
            next = (next + 1) % MEMO_SIZE;
            texts[i] = text;
            results[i] = null;
            unhidden[i] = null;
            unhiddenKnown[i] = false;
            return i;
        }

        synchronized Result of(String text) {
            int i = find(text);
            if (i < 0) {
                i = slot(text);
            }
            if (results[i] == null) {
                built++;
                if (nothingToFind(text)) {
                    results[i] = Result.NONE;
                } else if (isAscii(text)) {
                    results[i] = computeFully(text);
                } else {
                    // The variants start from the unhidden form; work it out here once, so a later unhidden()
                    // for the same text reuses it rather than unhiding again.
                    if (!unhiddenKnown[i]) {
                        unhidden[i] = computeUnhidden(text);
                        unhiddenKnown[i] = true;
                    }
                    Variant u = unhidden[i];
                    results[i] = computeFully(text, u == null ? Mapped.identity(text) : new Mapped(u.text(), u.from(), u.to()));
                }
            }
            return results[i];
        }

        synchronized Variant unhidden(String text) {
            int i = find(text);
            if (i < 0) {
                i = slot(text);
            }
            if (!unhiddenKnown[i]) {
                built++;
                unhidden[i] = computeUnhidden(text);
                unhiddenKnown[i] = true;
            }
            return unhidden[i];
        }
    }

    /**
     * Runs {@code op} with a memo open, so each text's forms are worked out once for everything {@code op} scans.
     * Nested calls share the outer memo.
     */
    public static <R, X extends Throwable> R withMemo(ScopedValue.CallableOp<? extends R, X> op) throws X {
        if (MEMO.isBound()) {
            return op.call();
        }
        return ScopedValue.where(MEMO, new Memo()).call(op);
    }

    /** How many times forms were worked out in the open memo, or -1 when none is open. For tests. */
    static int memoBuilds() {
        if (!MEMO.isBound()) {
            return -1;
        }
        Memo memo = MEMO.get();
        synchronized (memo) {
            return memo.built;
        }
    }

    /**
     * The variants of {@code text}, and whether decoding stopped at the depth bound.
     *
     * @param variants   forms to scan in addition to the original; each tagged with how it was made.
     *                   Never contains a form that matches the same as the original.
     * @param depthExceeded true when an encoded run was still decodable after {@link #MAX_DEPTH} layers
     * @param tooDeep    where in the original each such run is, as {@code {start, end}}, so a
     *                   caller that rewrites text can act on that run alone
     */
    public record Result(List<Variant> variants, boolean depthExceeded, List<int[]> tooDeep) {

        public static final Result NONE = new Result(List.of(), false, List.of());

        public Result(List<Variant> variants, boolean depthExceeded) {
            this(variants, depthExceeded, List.of());
        }

        public boolean isEmpty() {
            return variants.isEmpty() && !depthExceeded;
        }
    }

    /**
     * One form to scan.
     *
     * @param text   the form itself
     * @param how    how it was produced: {@code canonical}, {@code unhidden}, or the decodings applied,
     *               outermost first, such as {@code base64} or {@code url>base64}
     * @param source the stretch of the original text it came from — the whole text for the canonical
     *               form, the encoded run for a decoding. Lets a caller that removes matched text
     *               remove what actually arrived rather than a decoded string that is not there.
     * @param from   for each character of {@code text}, where in the original the characters it came
     *               from start; with {@code to}, see {@link #originalSpan}
     * @param to     for each character of {@code text}, where in the original they end (exclusive)
     */
    public record Variant(String text, String how, String source, int[] from, int[] to) {

        public Variant(String text, String how, String source) {
            this(text, how, source, null, null);
        }

        /**
         * The stretch of the original text that characters {@code [start, end)} of this form came from,
         * as {@code {start, end}}, or null when it is not known.
         *
         * <p>Exact for percent-encoding and HTML references: {@code %40} maps back to those three
         * characters. A decoded base64 character maps to its whole run, because part of a base64 run is
         * not something that can be cut out on its own. A canonical form maps to the whole stretch it was
         * made from, because whitespace and case folding do not keep positions.</p>
         */
        public int[] originalSpan(int start, int end) {
            if (from == null || to == null || start < 0 || end > text.length() || start >= end) {
                return null;
            }
            int lo = Integer.MAX_VALUE;
            int hi = -1;
            for (int i = start; i < end; i++) {
                lo = Math.min(lo, from[i]);
                hi = Math.max(hi, to[i]);
            }
            return new int[] {lo, hi};
        }
    }

    /** A text and, for each of its characters, the stretch of the original it came from. */
    private record Mapped(String text, int[] from, int[] to) {

        static Mapped identity(String text) {
            int[] from = new int[text.length()];
            int[] to = new int[text.length()];
            for (int i = 0; i < from.length; i++) {
                from[i] = i;
                to[i] = i + 1;
            }
            return new Mapped(text, from, to);
        }

        /** Every character of {@code text} mapped to {@code [lo, hi)} of the original. */
        static Mapped whole(String text, int lo, int hi) {
            int[] from = new int[text.length()];
            int[] to = new int[text.length()];
            java.util.Arrays.fill(from, lo);
            java.util.Arrays.fill(to, hi);
            return new Mapped(text, from, to);
        }

        int lo(int start, int end) {
            int lo = Integer.MAX_VALUE;
            for (int i = start; i < end; i++) {
                lo = Math.min(lo, from[i]);
            }
            return lo == Integer.MAX_VALUE ? 0 : lo;
        }

        int hi(int start, int end) {
            int hi = 0;
            for (int i = start; i < end; i++) {
                hi = Math.max(hi, to[i]);
            }
            return hi;
        }
    }

    /** Builds a {@link Mapped} one piece at a time. */
    private static final class MappedBuilder {
        private final StringBuilder text;
        private int[] from;
        private int[] to;

        MappedBuilder(int capacity) {
            text = new StringBuilder(capacity);
            from = new int[Math.max(capacity, 8)];
            to = new int[Math.max(capacity, 8)];
        }

        void append(char c, int lo, int hi) {
            if (text.length() == from.length) {
                from = java.util.Arrays.copyOf(from, from.length * 2);
                to = java.util.Arrays.copyOf(to, to.length * 2);
            }
            from[text.length()] = lo;
            to[text.length()] = hi;
            text.append(c);
        }

        void append(CharSequence s, int lo, int hi) {
            for (int i = 0; i < s.length(); i++) {
                if (text.length() == from.length) {
                    from = java.util.Arrays.copyOf(from, from.length * 2);
                    to = java.util.Arrays.copyOf(to, to.length * 2);
                }
                from[text.length()] = lo;
                to[text.length()] = hi;
                text.append(s.charAt(i));
            }
        }

        Mapped build() {
            return new Mapped(text.toString(), java.util.Arrays.copyOf(from, text.length()),
                    java.util.Arrays.copyOf(to, text.length()));
        }
    }

    /**
     * Builds the variants. Never throws on hostile input; {@code null} and empty give none. Inside
     * {@link #withMemo} a text's variants are built once and reused.
     */
    public static Result of(String text) {
        if (text == null || text.isEmpty()) {
            return Result.NONE;
        }
        return MEMO.isBound() ? MEMO.get().of(text) : compute(text);
    }

    private static Result compute(String text) {
        return nothingToFind(text) ? Result.NONE : computeFully(text);
    }

    /** {@link #compute} without the early exit. Package-private so a test can hold the early exit to it. */
    static Result computeFully(String text) {
        return computeFully(text, unhideMapped(text));
    }

    /**
     * @param unhidden the text's unhidden form, worked out once by the caller: it is needed twice below. When
     *                 unhiding changes nothing, the canonical form is the plain fold already in hand.
     */
    private static Result computeFully(String text, Mapped unhidden) {
        List<Variant> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String plain = simpleFold(text);
        seen.add(plain);

        boolean changed = !unhidden.text().equals(text);
        String canonical = changed ? simpleFold(unhidden.text()) : plain;
        if (seen.add(canonical)) {
            Mapped m = Mapped.whole(canonical, 0, text.length());
            out.add(new Variant(canonical, "canonical", text, m.from(), m.to()));
        }
        if (text.length() > MAX_DECODE_INPUT) {
            return new Result(List.copyOf(out), false);
        }

        List<int[]> tooDeep = new ArrayList<>();
        int[] budget = {MAX_RUNS};
        decodeLayers(Mapped.identity(text), null, "", 1, out, seen, tooDeep, budget);
        if (changed) {
            // An encoding hidden behind invisible characters or look-alikes is found only once they are gone.
            // Case is kept: base64 is case-sensitive. Its runs are not substrings of the original, so the
            // whole text is their source.
            decodeLayers(unhidden, text, "", 1, out, seen, tooDeep, budget);
        }
        return new Result(List.copyOf(out), !tooDeep.isEmpty(), List.copyOf(tooDeep));
    }

    /**
     * True when {@link #compute} would certainly find nothing, worked out in one pass with no copy of the text.
     * Most text a model reads or writes is plain ASCII prose, and for it {@code compute} used to fold the
     * whole text, map every character and run three expressions over it, about 0.9 ms per 10 KB, to find nothing.
     *
     * <p>For ASCII text {@code compute} finds something only through a decoding: ASCII has nothing to unhide,
     * and its canonical form is its plain fold, which is never a variant. A decoding needs a {@code %}, an
     * {@code &}, or a run that {@link #BASE64_RUN} would match and that decodes to text. This looks for exactly
     * those, with the same run boundaries ({@code =} padding aside, which decoding drops), and decodes the runs
     * with the same method, so it says "nothing" only when {@code compute} would.</p>
     */
    static boolean nothingToFind(String text) {
        if (text.length() > MAX_DECODE_INPUT) {
            // compute only canonicalizes such a text; for ASCII that is never a variant.
            return isAscii(text);
        }
        int runStart = -1;
        for (int i = 0, n = text.length(); i <= n; i++) {
            char c = i < n ? text.charAt(i) : ' ';
            if (c >= 0x80 || (c == '%' && startsPercentEscape(text, i)) || (c == '&' && startsHtmlReference(text, i))) {
                return false;
            }
            if (isBase64RunChar(c)) {
                if (runStart < 0) {
                    runStart = i;
                }
            } else if (runStart >= 0) {
                if (i - runStart >= MIN_BASE64_RUN && decodeBase64(text.substring(runStart, i)) != null) {
                    return false;
                }
                runStart = -1;
            }
        }
        return true;
    }

    /**
     * Whether a {@code %} at {@code i} starts an escape percent-decoding reads: two hex digits that follow, as
     * {@link #decodePercent} requires. A {@code %} in "50% off" does not, and such text has nothing to decode.
     */
    private static boolean startsPercentEscape(String text, int i) {
        return i + 2 < text.length() && hex(text.charAt(i + 1)) >= 0 && hex(text.charAt(i + 2)) >= 0;
    }

    /** Whether an {@code &} at {@code i} starts a character reference, as {@link #HTML_REF} reads one. */
    private static boolean startsHtmlReference(String text, int i) {
        return HTML_REF.matcher(text).region(i, Math.min(text.length(), i + 12)).lookingAt();
    }

    /** The characters of {@link #BASE64_RUN}'s class. */
    private static boolean isBase64RunChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '+' || c == '/' || c == '_' || c == '-';
    }

    /**
     * The text with invisible characters removed, tag characters decoded and look-alike letters folded,
     * keeping case and spacing, or null when that changes nothing.
     *
     * <p>For a detector whose patterns depend on case, such as an IBAN or a passport number, where the
     * lower-cased canonical form would not match. Each character maps back to exactly the characters of
     * the original it came from.</p>
     */
    public static Variant unhidden(String text) {
        if (text == null || text.isEmpty() || isAscii(text)) {
            return null;
        }
        return MEMO.isBound() ? MEMO.get().unhidden(text) : computeUnhidden(text);
    }

    private static Variant computeUnhidden(String text) {
        Mapped m = unhideMapped(text);
        return m.text().equals(text) ? null : new Variant(m.text(), "unhidden", text, m.from(), m.to());
    }

    /**
     * The canonical form alone: what a pattern should be matched against when the caller has only one
     * text to give it.
     */
    public static String canonicalize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return simpleFold(unhideMapped(text).text());
    }

    /**
     * NFKC, tag characters decoded, invisible characters removed, look-alikes folded. Case and spacing kept.
     *
     * <p>NFKC is applied to each character together with the combining marks that follow it, so that every
     * character of the result can be traced to the characters of the original it came from. For the text
     * these scans read, that is the same as normalizing the whole string: NFKC composes within such a group.</p>
     */
    private static Mapped unhideMapped(String text) {
        if (isAscii(text)) {
            // NFKC leaves ASCII alone, and no ASCII character is invisible, a tag character, a look-alike or
            // a combining mark: the text is its own unhidden form, character for character.
            return Mapped.identity(text);
        }
        MappedBuilder out = new MappedBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int start = i;
            char c = text.charAt(i);
            if (c < 0x80 && (i + 1 == text.length() || text.charAt(i + 1) < 0x80)) {
                // The same for one ASCII character that no combining mark follows.
                out.append(c, i, i + 1);
                i++;
                continue;
            }
            i += Character.charCount(text.codePointAt(i));
            while (i < text.length() && continuesCluster(text.codePointAt(i))) {
                i += Character.charCount(text.codePointAt(i));
            }
            String cluster = text.substring(start, i);
            String s = Normalizer.isNormalized(cluster, Normalizer.Form.NFKC)
                    ? cluster : Normalizer.normalize(cluster, Normalizer.Form.NFKC);
            for (int j = 0; j < s.length(); ) {
                int cp = s.codePointAt(j);
                j += Character.charCount(cp);
                if (cp >= 0xE0020 && cp <= 0xE007E) {
                    // Unicode tag characters: invisible, and each one carries an ASCII character.
                    out.append(String.valueOf((char) (cp - 0xE0000)), start, i);
                    continue;
                }
                if (isInvisible(cp)) {
                    continue;
                }
                if (cp < 0x10000) {
                    Character folded = HOMOGLYPHS.get((char) cp);
                    if (folded != null) {
                        out.append(String.valueOf(folded.charValue()), start, i);
                        continue;
                    }
                }
                out.append(new String(Character.toChars(cp)), start, i);
            }
        }
        return out.build();
    }

    private static boolean isAscii(String text) {
        for (int i = 0, n = text.length(); i < n; i++) {
            if (text.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }

    /** A combining mark or a Hangul vowel or final consonant: NFKC may join it to what precedes it. */
    private static boolean continuesCluster(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || (cp >= 0x1160 && cp <= 0x11FF) || (cp >= 0xD7B0 && cp <= 0xD7FF);
    }

    /** What the detectors already do for themselves: case and whitespace. A variant equal to this adds nothing. */
    private static String simpleFold(String text) {
        return WHITESPACE.matcher(text).replaceAll(" ").strip().toLowerCase(Locale.ROOT);
    }

    private static boolean isInvisible(int cp) {
        return (cp >= 0x200B && cp <= 0x200F)      // zero-width space, joiners, direction marks
                || (cp >= 0x202A && cp <= 0x202E)   // bidirectional embedding and override
                || (cp >= 0x2060 && cp <= 0x2064)   // word joiner, invisible operators
                || (cp >= 0x2066 && cp <= 0x2069)   // bidirectional isolates
                || cp == 0xFEFF || cp == 0x00AD || cp == 0x180E || cp == 0x034F
                || (cp >= 0xFE00 && cp <= 0xFE0F)   // variation selectors
                || (cp >= 0xE0000 && cp <= 0xE007F); // remaining tag characters
    }

    /**
     * @param source the stretch of the original this chain started from, or null at the top layer of the
     *               original itself, where each run is its own source
     */
    private static void decodeLayers(Mapped mapped, String source, String howSoFar, int depth, List<Variant> out,
                                     Set<String> seen, List<int[]> tooDeep, int[] budget) {
        for (Decoded d : decodeOnce(mapped, budget)) {
            Mapped dm = d.mapped;
            if (depth > MAX_DEPTH) {
                tooDeep.add(new int[] {dm.lo(0, dm.text().length()), dm.hi(0, dm.text().length())});
                return;
            }
            String how = howSoFar.isEmpty() ? d.how : howSoFar + ">" + d.how;
            String from = source != null ? source : d.run;
            if (seen.add(simpleFold(dm.text()))) {
                out.add(new Variant(dm.text(), how, from, dm.from(), dm.to()));
            }
            String canonical = canonicalize(dm.text());
            if (seen.add(canonical)) {
                Mapped cm = Mapped.whole(canonical, dm.lo(0, dm.text().length()), dm.hi(0, dm.text().length()));
                out.add(new Variant(canonical, how + ">canonical", from, cm.from(), cm.to()));
            }
            decodeLayers(dm, from, how, depth + 1, out, seen, tooDeep, budget);
        }
    }

    /** One decoding: the decoded text mapped to the original, its name, and the run of the parent it decoded. */
    private record Decoded(Mapped mapped, String how, String run) {
    }

    /** One layer: each base64 run on its own, and the whole text percent- and entity-decoded. */
    private static List<Decoded> decodeOnce(Mapped parent, int[] budget) {
        List<Decoded> out = new ArrayList<>();
        if (budget[0] <= 0 || parent.text().isEmpty()) {
            return out;
        }
        String text = parent.text();
        Matcher m = BASE64_RUN.matcher(text);
        while (m.find() && budget[0] > 0) {
            String run = m.group();
            String decoded = decodeBase64(run);
            if (decoded != null) {
                budget[0]--;
                // Every decoded character comes from the whole run: base64 packs bits across characters.
                out.add(new Decoded(Mapped.whole(decoded, parent.lo(m.start(), m.end()), parent.hi(m.start(), m.end())),
                        "base64", run));
            }
        }
        if (budget[0] > 0 && PERCENT.matcher(text).find()) {
            Mapped decoded = decodePercent(parent);
            if (decoded != null && !decoded.text().equals(text)) {
                budget[0]--;
                out.add(new Decoded(decoded, "url", text));
            }
        }
        if (budget[0] > 0 && HTML_REF.matcher(text).find()) {
            Mapped decoded = decodeHtml(parent);
            if (!decoded.text().equals(text)) {
                budget[0]--;
                out.add(new Decoded(decoded, "html", text));
            }
        }
        return out;
    }

    private static String decodeBase64(String run) {
        String body = run.replace("=", "");
        if (body.length() % 4 == 1) {
            return null;
        }
        byte[] bytes;
        try {
            boolean urlSafe = body.indexOf('-') >= 0 || body.indexOf('_') >= 0;
            if (urlSafe && (body.indexOf('+') >= 0 || body.indexOf('/') >= 0)) {
                return null;
            }
            bytes = (urlSafe ? Base64.getUrlDecoder() : Base64.getDecoder()).decode(pad(body));
        } catch (IllegalArgumentException e) {
            return null;
        }
        return printableUtf8(bytes);
    }

    private static String pad(String body) {
        int rem = body.length() % 4;
        return rem == 0 ? body : body + "=".repeat(4 - rem);
    }

    /**
     * The bytes as text, if they are valid UTF-8 and at least 90% printable and at least half
     * letters or digits. A base64 run that decodes to binary — a hash, a key, an image — is not text a model would read.
     */
    private static String printableUtf8(byte[] bytes) {
        if (bytes.length < 4) {
            return null;
        }
        String s = strictUtf8(bytes);
        if (s == null) {
            return null;
        }
        int printable = 0;
        int letters = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t' || !Character.isISOControl(c)) {
                printable++;
            }
            if (Character.isLetterOrDigit(c)) {
                // Digits count: an encoded card or social security number is mostly digits.
                letters++;
            }
        }
        return printable * 10 >= s.length() * 9 && letters * 2 >= s.length() ? s : null;
    }

    /**
     * The bytes as UTF-8 text, or null when they are not valid UTF-8. The same steps as
     * {@code CharsetDecoder.decode(ByteBuffer)} with errors reported, read from the result rather than thrown:
     * most base64-shaped runs in ordinary text are long words that decode to invalid UTF-8, and an
     * exception for each cost more than the rest of the check.
     */
    private static String strictUtf8(byte[] bytes) {
        java.nio.charset.CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        // UTF-8 never decodes to more chars than it has bytes.
        java.nio.CharBuffer out = java.nio.CharBuffer.allocate(bytes.length);
        java.nio.charset.CoderResult result = decoder.decode(ByteBuffer.wrap(bytes), out, true);
        if (result.isError()) {
            return null;
        }
        result = decoder.flush(out);
        if (result.isError() || result.isOverflow()) {
            return null;
        }
        return out.flip().toString();
    }

    /** Percent-decoding that tolerates stray {@code %} signs and decodes {@code +} as itself, not a space. */
    private static Mapped decodePercent(Mapped parent) {
        String text = parent.text();
        byte[] buf = new byte[text.length() * 4];
        // Where in the parent each byte came from: the escape, or the character it encodes.
        int[] byteStart = new int[buf.length];
        int[] byteEnd = new int[buf.length];
        int n = 0;
        for (int i = 0; i < text.length(); ) {
            char c = text.charAt(i);
            if (c == '%' && startsPercentEscape(text, i)) {
                byteStart[n] = i;
                byteEnd[n] = i + 3;
                buf[n++] = (byte) (hex(text.charAt(i + 1)) * 16 + hex(text.charAt(i + 2)));
                i += 3;
                continue;
            }
            if (c < 0x80) {
                // Most characters around an escape are ASCII: one byte, itself.
                byteStart[n] = i;
                byteEnd[n] = i + 1;
                buf[n++] = (byte) c;
                i++;
                continue;
            }
            int cp = text.codePointAt(i);
            int len = Character.charCount(cp);
            byte[] enc = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
            for (byte b : enc) {
                byteStart[n] = i;
                byteEnd[n] = i + len;
                buf[n++] = b;
            }
            i += len;
        }
        // Read as strict UTF-8 with errors reported in the result, not thrown (as strictUtf8 does for base64):
        // an escape that does not make valid UTF-8 is common in ordinary text, and an exception for each cost
        // more than the decoding.
        String decoded = strictUtf8(java.util.Arrays.copyOf(buf, n));
        if (decoded == null) {
            return null;
        }
        // Valid UTF-8, so each code point took exactly as many bytes as it takes to encode it again.
        MappedBuilder out = new MappedBuilder(decoded.length());
        int b = 0;
        for (int j = 0; j < decoded.length(); ) {
            int cp = decoded.codePointAt(j);
            int bytes = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            int first = byteStart[b];
            int last = byteEnd[b + bytes - 1];
            int lo = parent.lo(first, last);
            int hi = parent.hi(first, last);
            if (cp < 0x10000) {
                out.append((char) cp, lo, hi);
            } else {
                out.append(new String(Character.toChars(cp)), lo, hi);
            }
            b += bytes;
            j += Character.charCount(cp);
        }
        return out.build();
    }

    private static int hex(char c) {
        return Character.digit(c, 16);
    }

    private static Mapped decodeHtml(Mapped parent) {
        String text = parent.text();
        Matcher m = HTML_REF.matcher(text);
        MappedBuilder out = new MappedBuilder(text.length());
        int last = 0;
        while (m.find()) {
            for (int i = last; i < m.start(); i++) {
                out.append(text.substring(i, i + 1), parent.from()[i], parent.to()[i]);
            }
            out.append(htmlReference(m.group()), parent.lo(m.start(), m.end()), parent.hi(m.start(), m.end()));
            last = m.end();
        }
        for (int i = last; i < text.length(); i++) {
            out.append(text.substring(i, i + 1), parent.from()[i], parent.to()[i]);
        }
        return out.build();
    }

    /** What one character reference stands for, or the reference itself when it stands for nothing known. */
    private static String htmlReference(String ref) {
        String body = ref.substring(1, ref.length() - 1);
        try {
            if (body.startsWith("#x") || body.startsWith("#X")) {
                return codePoint(Integer.parseInt(body.substring(2), 16), ref);
            } else if (body.startsWith("#")) {
                return codePoint(Integer.parseInt(body.substring(1)), ref);
            }
            return NAMED_ENTITIES.getOrDefault(body.toLowerCase(Locale.ROOT), ref);
        } catch (NumberFormatException e) {
            // Leave the reference as it was.
            return ref;
        }
    }

    private static String codePoint(int cp, String fallback) {
        return Character.isValidCodePoint(cp) && cp != 0 ? new String(Character.toChars(cp)) : fallback;
    }

    private static Map<Character, Character> buildHomoglyphs() {
        Map<Character, Character> m = new java.util.HashMap<>();
        // Cyrillic
        String cyr = "аеорсухіјѕԁԛԝАВЕКМНОРСТХУІЈЅԌ";
        String lat = "aeopcyxijsdqwABEKMHOPCTXYIJSG";
        for (int i = 0; i < cyr.length(); i++) {
            m.put(cyr.charAt(i), lat.charAt(i));
        }
        // Greek
        String grk = "αοινρτυΑΒΕΖΗΙΚΜΝΟΡΤΥΧ";
        String gl = "aoivptuABEZHIKMNOPTYX";
        for (int i = 0; i < grk.length(); i++) {
            m.put(grk.charAt(i), gl.charAt(i));
        }
        return Map.copyOf(m);
    }
}
