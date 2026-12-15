package com.picomirror.scrcpy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java representation and parser for installed phone apps ({@code pm list packages -3}).
 */
public final class RemoteAppInfo {

    private static final Map<String, String> KNOWN_APPS;
    private static final Set<String> GENERIC_SEGMENTS;
    private static final Set<String> TLD_SEGMENTS;

    static {
        Map<String, String> m = new HashMap<>();
        // Popular Chinese apps
        m.put("com.tencent.mm", "微信");
        m.put("com.tencent.mobileqq", "QQ");
        m.put("com.tencent.tim", "TIM");
        m.put("com.tencent.wework", "企业微信");
        m.put("com.ss.android.lark", "飞书");
        m.put("com.larksuite.suite", "Lark 飞书");
        m.put("com.alibaba.android.rimet", "钉钉");
        m.put("com.xingin.xhs", "小红书");
        m.put("com.ss.android.ugc.aweme", "抖音");
        m.put("com.ss.android.ugc.aweme.lite", "抖音极速版");
        m.put("com.smile.gifmaker", "快手");
        m.put("tv.danmaku.bili", "哔哩哔哩");
        m.put("com.bilibili.app.in", "哔哩哔哩");
        m.put("com.taobao.taobao", "淘宝");
        m.put("com.taobao.idlefish", "闲鱼");
        m.put("com.tmall.wireless", "天猫");
        m.put("com.jingdong.app.mall", "京东");
        m.put("com.xunmeng.pinduoduo", "拼多多");
        m.put("com.sankuai.meituan", "美团");
        m.put("com.sankuai.meituan.takeoutnew", "美团外卖");
        m.put("me.ele", "饿了么");
        m.put("com.dianping.v1", "大众点评");
        m.put("com.autonavi.minimap", "高德地图");
        m.put("com.baidu.BaiduMap", "百度地图");
        m.put("com.eg.android.AlipayGphone", "支付宝");
        m.put("com.netease.cloudmusic", "网易云音乐");
        m.put("com.tencent.qqmusic", "QQ音乐");
        m.put("com.kugou.android", "酷狗音乐");
        m.put("com.sina.weibo", "微博");
        m.put("com.zhihu.android", "知乎");
        m.put("com.douban.frodo", "豆瓣");
        m.put("com.tencent.qqlive", "腾讯视频");
        m.put("com.qiyi.video", "爱奇艺");
        m.put("com.youku.phone", "优酷");
        m.put("com.tencent.wemeet.app", "腾讯会议");
        m.put("com.tencent.weread", "微信读书");
        m.put("com.baidu.netdisk", "百度网盘");
        m.put("com.alicloud.databox", "阿里云盘");
        m.put("com.quark.browser", "夸克");
        m.put("com.sdu.didi.psnger", "滴滴出行");
        m.put("com.MobileTicket", "铁路12306");
        m.put("ctrip.android.view", "携程旅行");
        m.put("com.larus.nova", "豆包");
        m.put("com.deepseek.chat", "DeepSeek");
        m.put("com.moonshot.kimichat", "Kimi");
        m.put("com.dragon.read", "番茄免费小说");
        m.put("com.wps.moffice_eng", "WPS Office");
        m.put("cn.wps.moffice_eng", "WPS Office");
        // Popular global apps
        m.put("com.android.chrome", "Chrome");
        m.put("com.google.android.youtube", "YouTube");
        m.put("com.google.android.apps.youtube.music", "YouTube Music");
        m.put("org.telegram.messenger", "Telegram");
        m.put("org.telegram.messenger.web", "Telegram");
        m.put("com.twitter.android", "X");
        m.put("com.whatsapp", "WhatsApp");
        m.put("com.instagram.android", "Instagram");
        m.put("com.facebook.katana", "Facebook");
        m.put("com.facebook.orca", "Messenger");
        m.put("com.zhiliaoapp.musically", "TikTok");
        m.put("com.ss.android.ugc.trill", "TikTok");
        m.put("com.spotify.music", "Spotify");
        m.put("com.netflix.mediaclient", "Netflix");
        m.put("com.google.android.gm", "Gmail");
        m.put("com.google.android.apps.maps", "Google Maps");
        m.put("com.google.android.apps.photos", "Google Photos");
        m.put("com.google.android.apps.docs", "Google Drive");
        m.put("com.discord", "Discord");
        m.put("com.openai.chatgpt", "ChatGPT");
        m.put("com.anthropic.claude", "Claude");
        m.put("notion.id", "Notion");
        m.put("com.github.android", "GitHub");
        m.put("com.Slack", "Slack");
        m.put("us.zoom.videomeetings", "Zoom");
        m.put("com.reddit.frontpage", "Reddit");
        m.put("com.valvesoftware.android.steam.community", "Steam");
        m.put("com.miHoYo.Yuanshen", "原神");
        m.put("com.tencent.tmgp.sgame", "王者荣耀");
        KNOWN_APPS = Collections.unmodifiableMap(m);

        GENERIC_SEGMENTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                "android", "app", "apps", "mobile", "client", "phone", "lite",
                "global", "cn", "in", "hd", "pro", "plus", "main", "view", "new",
                "release", "official", "free", "pad"
        )));

        TLD_SEGMENTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                "com", "org", "net", "cn", "io", "me", "tv", "co", "us", "uk", "jp", "de", "gov", "edu"
        )));
    }

    public final String packageName;
    public final String label;

    public RemoteAppInfo(String packageName, String label) {
        this.packageName = packageName != null ? packageName.trim() : "";
        this.label = (label != null && !label.trim().isEmpty())
                ? label.trim()
                : friendlyLabel(this.packageName);
    }

    /**
     * Parse output of {@code pm list packages -3} (or {@code pm list packages -f}) into sorted {@link RemoteAppInfo} items.
     */
    public static List<RemoteAppInfo> parsePackageList(String pmListOutput) {
        List<RemoteAppInfo> list = new ArrayList<>();
        if (pmListOutput == null || pmListOutput.trim().isEmpty()) {
            return list;
        }

        Set<String> seen = new LinkedHashSet<>();
        String[] lines = pmListOutput.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("package:")) {
                continue;
            }
            String rest = trimmed.substring("package:".length()).trim();
            // Handle optional "-f" format: "package:/data/app/.../base.apk=com.example.foo"
            int eq = rest.lastIndexOf('=');
            String pkg = (eq >= 0 ? rest.substring(eq + 1) : rest).trim();
            if (pkg.isEmpty() || !isValidPackageName(pkg)) {
                continue;
            }
            if (seen.add(pkg)) {
                list.add(new RemoteAppInfo(pkg, friendlyLabel(pkg)));
            }
        }

        // Known apps first, then alphabetical by label and package name
        list.sort((a, b) -> {
            boolean aKnown = KNOWN_APPS.containsKey(a.packageName);
            boolean bKnown = KNOWN_APPS.containsKey(b.packageName);
            if (aKnown != bKnown) {
                return aKnown ? -1 : 1;
            }
            int cmp = a.label.compareToIgnoreCase(b.label);
            if (cmp != 0) {
                return cmp;
            }
            return a.packageName.compareTo(b.packageName);
        });

        return list;
    }

    public static String friendlyLabel(String packageName) {
        if (packageName == null || packageName.trim().isEmpty()) {
            return "";
        }
        String pkg = packageName.trim();
        String known = KNOWN_APPS.get(pkg);
        if (known != null) {
            return known;
        }

        String[] parts = pkg.split("\\.");
        String chosen = null;
        for (int i = parts.length - 1; i >= 0; i--) {
            String seg = parts[i].trim();
            if (seg.isEmpty()) {
                continue;
            }
            String lower = seg.toLowerCase(Locale.US);
            if (GENERIC_SEGMENTS.contains(lower) || TLD_SEGMENTS.contains(lower)) {
                continue;
            }
            chosen = seg;
            break;
        }
        if (chosen == null) {
            chosen = parts[parts.length - 1];
        }
        return formatSegment(chosen);
    }

    private static String formatSegment(String seg) {
        if (seg == null || seg.isEmpty()) {
            return "";
        }
        String spaced = seg.replace('_', ' ').replace('-', ' ').trim();
        String[] words = spaced.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            // Preserve intentional mixed/uppercase acronyms (e.g. "QQ", "WPS", "BaiduMap")
            boolean hasUpper = false;
            for (int i = 0; i < w.length(); i++) {
                if (Character.isUpperCase(w.charAt(i))) {
                    hasUpper = true;
                    break;
                }
            }
            if (hasUpper) {
                sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
            } else {
                sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase(Locale.US));
            }
        }
        return sb.length() > 0 ? sb.toString() : seg;
    }

    private static boolean isValidPackageName(String pkg) {
        if (pkg.length() < 3 || pkg.indexOf('.') < 0) {
            return false;
        }
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
