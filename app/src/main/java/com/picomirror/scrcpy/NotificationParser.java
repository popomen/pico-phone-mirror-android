package com.picomirror.scrcpy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser for Android {@code dumpsys notification --noredact} output
 * and smart low-false-positive OTP / verification code extractor (Android 10-16).
 */
public final class NotificationParser {

    public static final String CMD_DUMPSYS_NOTIFICATION = "dumpsys notification --noredact 2>/dev/null";

    private static final int FLAG_ONGOING_EVENT = 0x00000002;
    private static final int FLAG_FOREGROUND_SERVICE = 0x00000040;
    private static final int FLAG_GROUP_SUMMARY = 0x00000200;

    private static final Set<String> IGNORED_SYSTEM_PACKAGES = new HashSet<>();
    static {
        IGNORED_SYSTEM_PACKAGES.add("android");
        IGNORED_SYSTEM_PACKAGES.add("com.android.systemui");
        IGNORED_SYSTEM_PACKAGES.add("com.android.providers.downloads");
        IGNORED_SYSTEM_PACKAGES.add("com.picomirror.app");
    }

    private static final Pattern RECORD_START_PATTERN = Pattern.compile(
            "NotificationRecord\\([^\\r\\n]*\\bpkg=([^\\s,):]+)");
    private static final Pattern RECORD_KEY_COLON_PATTERN = Pattern.compile(
            "\\bkey=(.+?):\\s+Notification\\(");
    private static final Pattern RECORD_KEY_FALLBACK_PATTERN = Pattern.compile(
            "\\bkey=([^\\s)]+)");
    private static final Pattern RECORD_ID_PATTERN = Pattern.compile(
            "\\bid=(-?\\d+)\\b");
    private static final Pattern FLAGS_HEX_PATTERN = Pattern.compile(
            "\\bflags=0x([0-9a-fA-F]+)\\b");
    private static final Pattern POST_TIME_PATTERN = Pattern.compile(
            "\\b(?:postTime|mPostTime)=(\\d+)\\b");
    private static final Pattern WHEN_TIME_PATTERN = Pattern.compile(
            "\\bwhen=(\\d{10,})\\b");
    private static final Pattern EXTRA_LINE_PATTERN = Pattern.compile(
            "^\\s*android\\.(title|text|bigText|subText)\\s*=\\s*(.*)$");
    private static final Pattern TYPED_VALUE_PATTERN = Pattern.compile(
            "^(?:String|SpannableString|SpannableStringBuilder|CharSequence|StringBuilder)\\s*\\((.*)\\)$");
    private static final Pattern TYPED_OPEN_PATTERN = Pattern.compile(
            "^(?:String|SpannableString|SpannableStringBuilder|CharSequence|StringBuilder)\\s*\\((.*)$");

    // OTP detection patterns
    private static final Pattern OTP_KEYWORD_PATTERN = Pattern.compile(
            "(验证码|动态码|动态密码|校验码|确认码|安全码|登录码|动态口令|口令|随机码|短信码)"
                    + "|(?i)\\b(verification|passcode|otp|code|pin)\\b");
    private static final Pattern DIGIT_RUN_PATTERN = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)");
    private static final Pattern NON_OTP_PREFIX_PATTERN = Pattern.compile(
            "(?i)(尾号|卡号|账号|手机号|电话|热线|客服|致电|拨打|联系|订单号|单号|快递单号|房间号"
                    + "|ending\\s+in|card|tel|call|phone|order|ext|no\\.)\\s*[:：#\\-\\s]*$");

    private NotificationParser() {}

    public static final class PhoneNotification {
        public final String key;
        public final String packageName;
        public final String title;
        public final String text;
        public final String otpCode;
        public final long postTime;

        public PhoneNotification(
                String key,
                String packageName,
                String title,
                String text,
                String otpCode,
                long postTime
        ) {
            this.key = key != null ? key : "";
            this.packageName = packageName != null ? packageName : "";
            this.title = title != null ? title : "";
            this.text = text != null ? text : "";
            this.otpCode = otpCode != null ? otpCode : "";
            this.postTime = postTime;
        }
    }

    /**
     * Parse {@code dumpsys notification --noredact} output into clean active notifications.
     */
    public static List<PhoneNotification> parseDumpsysNotification(String raw) {
        List<PhoneNotification> result = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }

        String[] lines = raw.split("\\r?\\n");
        boolean sawNotificationListSection = false;
        RecordBuilder current = null;
        String multilineField = null;
        StringBuilder multilineBuf = null;
        int multilineLines = 0;
        Map<String, PhoneNotification> deduped = new LinkedHashMap<>();

        for (String line : lines) {
            String trimmed = line.trim();

            if (trimmed.equals("Notification List:") || trimmed.startsWith("Notification List:")) {
                sawNotificationListSection = true;
                continue;
            }

            // Stop parsing active notifications if we transition to archive/history/zen sections
            if (sawNotificationListSection && isSectionBoundary(line, trimmed)) {
                commitMultiline(current, multilineField, multilineBuf);
                multilineField = null;
                multilineBuf = null;
                flushRecord(current, deduped);
                current = null;
                break;
            }

            Matcher startMatcher = RECORD_START_PATTERN.matcher(line);
            if (startMatcher.find()) {
                commitMultiline(current, multilineField, multilineBuf);
                multilineField = null;
                multilineBuf = null;
                flushRecord(current, deduped);
                current = new RecordBuilder();
                current.packageName = startMatcher.group(1).trim();

                Matcher keyColon = RECORD_KEY_COLON_PATTERN.matcher(line);
                if (keyColon.find()) {
                    current.key = keyColon.group(1).trim();
                } else {
                    Matcher keyFallback = RECORD_KEY_FALLBACK_PATTERN.matcher(line);
                    if (keyFallback.find()) {
                        String k = keyFallback.group(1).trim();
                        if (k.endsWith(":")) {
                            k = k.substring(0, k.length() - 1);
                        }
                        current.key = k;
                    }
                }

                Matcher idMatcher = RECORD_ID_PATTERN.matcher(line);
                if (idMatcher.find()) {
                    current.id = idMatcher.group(1);
                }

                parseFlags(line, current);
                continue;
            }

            if (current == null) {
                continue;
            }

            // Continue collecting multi-line typed CharSequence values such as multi-line SMS text
            if (multilineField != null) {
                if (trimmed.equals("}") || trimmed.startsWith("android.") || multilineLines >= 6) {
                    commitMultiline(current, multilineField, multilineBuf);
                    multilineField = null;
                    multilineBuf = null;
                    // Fall through to parse current line normally
                } else {
                    multilineLines++;
                    if (trimmed.endsWith(")")) {
                        String piece = trimmed.substring(0, trimmed.length() - 1).trim();
                        if (!piece.isEmpty()) {
                            if (multilineBuf.length() > 0) multilineBuf.append('\n');
                            multilineBuf.append(piece);
                        }
                        commitMultiline(current, multilineField, multilineBuf);
                        multilineField = null;
                        multilineBuf = null;
                    } else {
                        if (!trimmed.isEmpty()) {
                            if (multilineBuf.length() > 0) multilineBuf.append('\n');
                            multilineBuf.append(trimmed);
                        }
                    }
                    continue;
                }
            }

            parseFlags(line, current);

            if (current.postTime <= 0L) {
                Matcher pm = POST_TIME_PATTERN.matcher(line);
                if (pm.find()) {
                    current.postTime = parseLongSafe(pm.group(1));
                } else if (current.whenTime <= 0L) {
                    Matcher wm = WHEN_TIME_PATTERN.matcher(line);
                    if (wm.find()) {
                        current.whenTime = parseLongSafe(wm.group(1));
                    }
                }
            }

            Matcher extraMatcher = EXTRA_LINE_PATTERN.matcher(line);
            if (extraMatcher.find()) {
                String field = extraMatcher.group(1);
                String rawVal = extraMatcher.group(2).trim();
                if (!rawVal.endsWith(")")) {
                    Matcher openM = TYPED_OPEN_PATTERN.matcher(rawVal);
                    if (openM.matches()) {
                        multilineField = field;
                        multilineBuf = new StringBuilder(openM.group(1).trim());
                        multilineLines = 0;
                        continue;
                    }
                }
                String val = extractExtraValue(rawVal);
                assignField(current, field, val);
            }
        }

        commitMultiline(current, multilineField, multilineBuf);
        flushRecord(current, deduped);

        result.addAll(deduped.values());
        result.sort(Comparator.comparingLong((PhoneNotification n) -> n.postTime).reversed());
        return result;
    }

    private static void commitMultiline(RecordBuilder rec, String field, StringBuilder buf) {
        if (rec == null || field == null || buf == null) {
            return;
        }
        String val = buf.toString().trim();
        if (!val.isEmpty() && !"null".equalsIgnoreCase(val) && !"REDACTED".equals(val)) {
            assignField(rec, field, val);
        }
    }

    private static void assignField(RecordBuilder rec, String field, String val) {
        if (rec == null || field == null || val == null || val.isEmpty()) {
            return;
        }
        switch (field) {
            case "title":
                if (rec.title.isEmpty()) {
                    rec.title = val;
                }
                break;
            case "text":
                if (rec.text.isEmpty()) {
                    rec.text = val;
                }
                break;
            case "bigText":
                if (val.length() > rec.bigText.length()) {
                    rec.bigText = val;
                }
                break;
            case "subText":
                if (rec.subText.isEmpty()) {
                    rec.subText = val;
                }
                break;
            default:
                break;
        }
    }

    private static boolean isSectionBoundary(String rawLine, String trimmed) {
        if (trimmed.isEmpty()) {
            return false;
        }
        // Top-level dumpsys sections are indented by 0..2 spaces
        int indent = 0;
        while (indent < rawLine.length() && rawLine.charAt(indent) == ' ') {
            indent++;
        }
        if (indent > 2) {
            return false;
        }
        return trimmed.startsWith("Snoozed notifications:")
                || trimmed.startsWith("Notification History:")
                || trimmed.startsWith("Historical Notifications:")
                || trimmed.startsWith("Archive")
                || trimmed.startsWith("Zen Mode:")
                || trimmed.startsWith("Attention Helper")
                || trimmed.startsWith("Aggregate Stats:")
                || trimmed.startsWith("Ranking Config:")
                || trimmed.startsWith("Listeners (");
    }

    private static void parseFlags(String line, RecordBuilder rec) {
        Matcher fm = FLAGS_HEX_PATTERN.matcher(line);
        if (fm.find()) {
            try {
                rec.flags |= (int) Long.parseLong(fm.group(1), 16);
            } catch (NumberFormatException ignored) {}
        }
    }

    private static String extractExtraValue(String rawVal) {
        if (rawVal == null) {
            return "";
        }
        String trimmed = rawVal.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) || "REDACTED".equals(trimmed)) {
            return "";
        }
        // Handle Android 11+ redacted length placeholders like "String [length=14]"
        if (trimmed.matches("^[A-Za-z0-9_$.]+\\s*\\[length=\\d+\\]$")) {
            return "";
        }
        Matcher m = TYPED_VALUE_PATTERN.matcher(trimmed);
        if (m.matches()) {
            trimmed = m.group(1).trim();
        }
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) || "REDACTED".equals(trimmed)) {
            return "";
        }
        return trimmed;
    }

    private static void flushRecord(RecordBuilder rec, Map<String, PhoneNotification> out) {
        if (rec == null || rec.packageName == null || rec.packageName.isEmpty()) {
            return;
        }
        if (IGNORED_SYSTEM_PACKAGES.contains(rec.packageName)) {
            return;
        }

        String title = rec.title;
        String text = rec.bigText.length() > rec.text.length() ? rec.bigText : rec.text;
        if (text.isEmpty() && !rec.subText.isEmpty()) {
            text = rec.subText;
        }
        if (title.isEmpty() && text.isEmpty()) {
            return;
        }

        String otp = extractOtpCode(title, text);

        boolean isOngoing = (rec.flags & (FLAG_ONGOING_EVENT | FLAG_FOREGROUND_SERVICE)) != 0;
        boolean isGroupSummary = (rec.flags & FLAG_GROUP_SUMMARY) != 0;
        if (isOngoing && otp.isEmpty()) {
            return;
        }
        if (isGroupSummary && text.isEmpty() && otp.isEmpty()) {
            return;
        }

        long ts = rec.postTime > 0L ? rec.postTime : rec.whenTime;
        String key = rec.key;
        if (key == null || key.isEmpty()) {
            key = rec.packageName + "|" + rec.id + "|" + ts;
        }

        PhoneNotification notif = new PhoneNotification(key, rec.packageName, title, text, otp, ts);
        out.put(key, notif);
    }

    /**
     * Extract a 4-8 digit verification / OTP code only when OTP keywords are present
     * near the candidate digits, avoiding years (e.g. 2025/2026), amounts, card tails,
     * and phone/hotline numbers.
     */
    public static String extractOtpCode(String title, String text) {
        String t = title != null ? title.trim() : "";
        String b = text != null ? text.trim() : "";
        String combined;
        if (t.isEmpty()) {
            combined = b;
        } else if (b.isEmpty()) {
            combined = t;
        } else {
            combined = t + "\n" + b;
        }
        if (combined.isEmpty()) {
            return "";
        }

        List<int[]> keywordSpans = new ArrayList<>();
        Matcher kwMatcher = OTP_KEYWORD_PATTERN.matcher(combined);
        while (kwMatcher.find()) {
            keywordSpans.add(new int[] { kwMatcher.start(), kwMatcher.end() });
        }
        if (keywordSpans.isEmpty()) {
            return "";
        }

        boolean keywordInTitle = !t.isEmpty() && OTP_KEYWORD_PATTERN.matcher(t).find();

        String bestCode = "";
        int bestScore = Integer.MIN_VALUE;

        Matcher numMatcher = DIGIT_RUN_PATTERN.matcher(combined);
        while (numMatcher.find()) {
            String digits = numMatcher.group(1);
            int start = numMatcher.start(1);
            int end = numMatcher.end(1);

            if (isLikelyNonOtpNumber(combined, start, end, digits)) {
                continue;
            }

            int bestDist = Integer.MAX_VALUE;
            boolean bestAfterKw = false;
            boolean bestSameSentence = false;

            for (int[] kw : keywordSpans) {
                int kwStart = kw[0];
                int kwEnd = kw[1];
                int dist;
                boolean afterKw;
                String between;
                if (start >= kwEnd) {
                    dist = start - kwEnd;
                    afterKw = true;
                    between = combined.substring(kwEnd, start);
                } else if (end <= kwStart) {
                    dist = kwStart - end;
                    afterKw = false;
                    between = combined.substring(end, kwStart);
                } else {
                    dist = 0;
                    afterKw = true;
                    between = "";
                }

                boolean sameSentence = !containsSentenceBreak(between);
                if (dist < bestDist || (dist == bestDist && afterKw && !bestAfterKw)) {
                    bestDist = dist;
                    bestAfterKw = afterKw;
                    bestSameSentence = sameSentence;
                }
            }

            // Must be reasonably close to a keyword (or keyword in title for a concise body)
            int maxAllowedDist = keywordInTitle ? 80 : 48;
            if (bestDist > maxAllowedDist) {
                continue;
            }

            int score = 1000 - (bestDist * 10);
            if (bestAfterKw) {
                score += 60;
            }
            if (bestSameSentence) {
                score += 80;
            }
            if (digits.length() == 6) {
                score += 25;
            } else if (digits.length() == 4) {
                score += 10;
            }

            if (score > bestScore) {
                bestScore = score;
                bestCode = digits;
            }
        }

        return bestCode;
    }

    private static boolean isLikelyNonOtpNumber(String text, int start, int end, String digits) {
        int len = text.length();

        // Reject 4-digit current/recent years (e.g. 2020..2035) and date-formatted years
        if (digits.length() == 4) {
            int val = Integer.parseInt(digits);
            if (val >= 2020 && val <= 2035) {
                return true;
            }
            if (val >= 1900 && val <= 2099 && end < len) {
                char next = text.charAt(end);
                if (next == '年' || next == '-' || next == '/') {
                    return true;
                }
            }
        }

        // Reject hyphenated multi-part numbers (e.g. 400-123-4567, 010-88886666, 2026-03-15)
        // while allowing letter-prefixed codes like "G-654321"
        if (start >= 2 && text.charAt(start - 1) == '-' && Character.isDigit(text.charAt(start - 2))) {
            return true;
        }
        if (end + 1 < len && text.charAt(end) == '-' && Character.isDigit(text.charAt(end + 1))) {
            return true;
        }

        // Reject decimal / version numbers (e.g. 1234.56, v1.2345)
        if (start >= 2 && text.charAt(start - 1) == '.' && Character.isDigit(text.charAt(start - 2))) {
            return true;
        }
        if (end + 1 < len && text.charAt(end) == '.' && Character.isDigit(text.charAt(end + 1))) {
            return true;
        }

        // Reject currency symbols immediately before digits
        int p = start - 1;
        while (p >= 0 && text.charAt(p) == ' ') {
            p--;
        }
        if (p >= 0) {
            char prev = text.charAt(p);
            if (prev == '¥' || prev == '￥' || prev == '$' || prev == '€' || prev == '£') {
                return true;
            }
        }

        // Reject date/money/percentage units immediately after digits
        if (end < len) {
            char next = text.charAt(end);
            if (next == '年' || next == '月' || next == '日' || next == '元' || next == '块'
                    || next == '%' || next == '℃') {
                return true;
            }
            String after = text.substring(end, Math.min(len, end + 3)).toLowerCase(Locale.US);
            if (after.startsWith("kb") || after.startsWith("mb") || after.startsWith("gb")) {
                return true;
            }
        }

        // Reject card tails, hotlines, phone numbers, and order numbers right before the digits
        int prefixStart = Math.max(0, start - 16);
        String prefix = text.substring(prefixStart, start);
        if (NON_OTP_PREFIX_PATTERN.matcher(prefix).find()) {
            return true;
        }

        return false;
    }

    private static boolean containsSentenceBreak(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == ';') {
                return true;
            }
        }
        return false;
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static final class RecordBuilder {
        String key = "";
        String packageName = "";
        String id = "";
        int flags = 0;
        long postTime = 0L;
        long whenTime = 0L;
        String title = "";
        String text = "";
        String bigText = "";
        String subText = "";
    }
}
