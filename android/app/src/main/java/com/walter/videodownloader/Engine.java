package com.walter.videodownloader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class Engine {

    public interface Progress {
        void onStatus(String msg, int percent);
    }

    // YouTube sign-in cookies, captured by the app's sign-in door.
    // When YouTube flags the phone and demands sign-in to prove it
    // is not a bot, these ride on the web/TV clients and clear it.
    private static volatile String ytCookies = null;
    public static void setYtCookies(String cookies) { ytCookies = cookies; }
    public static boolean hasYtCookies() { return ytCookies != null && ytCookies.contains("SAPISID"); }

    private static final String UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36";
    private static final String UA_YT =
        "com.google.android.youtube/20.10.38 (Linux; U; Android 14; Pixel 8) gzip";

    public static String sanitize(String name) {
        if (name == null) name = "";
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (name.length() > 120) name = name.substring(0, 120);
        if (name.isEmpty()) name = "video";
        return name;
    }

    private static HttpURLConnection open(String url, String ua) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(30000);
        c.setReadTimeout(0);
        c.setRequestProperty("User-Agent", ua);
        return c;
    }

    private static String readText(String url, String ua, int maxBytes) throws Exception {
        HttpURLConnection c = open(url, ua);
        InputStream in = new BufferedInputStream(c.getInputStream());
        byte[] buf = new byte[8192];
        StringBuilder sb = new StringBuilder();
        int total = 0, n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) break;
            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        in.close();
        return sb.toString();
    }

    private static String resolve(String base, String rel) throws Exception {
        return new URL(new URL(base), rel).toString();
    }

    // ---------- entry point ----------

    public static File download(String pageUrl, File outDir, Progress progress) throws Exception {
        outDir.mkdirs();
        String lower = pageUrl.toLowerCase();
        if (isMediaUrl(lower)) {
            return downloadMedia(pageUrl, outDir, null, progress);
        }
        String ytId = youtubeId(pageUrl);
        if (ytId != null) {
            return downloadYouTube(ytId, outDir, progress);
        }
        if (isHiAnime(pageUrl)) {
            return downloadHiAnime(pageUrl, outDir, progress);
        }
        progress.onStatus("Reading the page...", -1);
        String html = readText(pageUrl, UA_DESKTOP, 3_000_000);
        String media = findMediaInHtml(html, pageUrl);
        if (media == null) {
            throw new Exception("No video found on that page.");
        }
        String title = visibleTitle(html);
        return downloadMedia(media, outDir, title, progress);
    }

    private static boolean isMediaUrl(String lower) {
        String clean = lower.split("[?#]")[0];
        return clean.endsWith(".mp4") || clean.endsWith(".webm") || clean.endsWith(".mkv")
            || clean.endsWith(".m3u8") || clean.endsWith(".ts") || clean.endsWith(".mov");
    }

    // The name a person sees on the page: first heading first, then the
    // browser title (site name stripped), then og:title, then nothing.
    private static String visibleTitle(String html) {
        Matcher h1 = Pattern.compile("(?is)<h1[^>]*>(.*?)</h1>").matcher(html);
        if (h1.find()) {
            String t = cleanTitle(h1.group(1));
            if (t.length() >= 3 && t.length() <= 150) return t;
        }
        Matcher tt = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);
        if (tt.find()) {
            String t = cleanTitle(tt.group(1));
            t = stripSiteSuffix(t);
            if (t.length() >= 3) return t;
        }
        Matcher og = Pattern.compile("(?i)<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)").matcher(html);
        if (og.find()) {
            String t = cleanTitle(og.group(1));
            if (t.length() >= 3) return t;
        }
        return null;
    }

    private static String cleanTitle(String raw) {
        if (raw == null) return "";
        String t = raw.replaceAll("(?is)<[^>]+>", " ");
        t = android.text.Html.fromHtml(t).toString();
        t = t.replaceAll("\\s+", " ").trim();
        if (t.regionMatches(true, 0, "Watch ", 0, 6)) t = t.substring(6).trim();
        return t;
    }

    private static String stripSiteSuffix(String t) {
        for (String sep : new String[]{" | ", " - ", " \u2013 ", " \u2014 "}) {
            int idx = t.lastIndexOf(sep);
            if (idx > 10) {
                String suffix = t.substring(idx + sep.length()).trim();
                if (suffix.length() <= 40) return t.substring(0, idx).trim();
            }
        }
        return t;
    }

    private static String youtubeId(String url) {
        Matcher m = Pattern.compile("(?:youtube\\.com/(?:watch\\?[^#]*v=|shorts/|embed/|live/)|youtu\\.be/)([A-Za-z0-9_-]{11})").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    private static String findMediaInHtml(String html, String base) throws Exception {
        List<String> mp4 = new ArrayList<>(), m3u8 = new ArrayList<>(), webm = new ArrayList<>();
        String[] patterns = {
            "(?i)<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)",
            "(?i)<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']og:video",
            "(?i)<(?:video|source)[^>]+src=[\"']([^\"']+)",
            "(https?://[^\\s\"'<>\\\\]+?\\.(?:mp4|webm|m3u8)(?:\\?[^\\s\"'<>]*)?)"
        };
        for (String p : patterns) {
            Matcher m = Pattern.compile(p).matcher(html);
            while (m.find()) {
                String u = m.group(1).replace("&amp;", "&").replace("\\/", "/");
                try { u = resolve(base, u); } catch (Exception e) { continue; }
                String l = u.toLowerCase();
                if (l.contains(".m3u8")) m3u8.add(u);
                else if (l.contains(".webm")) webm.add(u);
                else if (l.contains(".mp4")) mp4.add(u);
            }
        }
        if (!mp4.isEmpty()) return mp4.get(0);
        if (!m3u8.isEmpty()) return m3u8.get(0);
        if (!webm.isEmpty()) return webm.get(0);
        return null;
    }

    // ---------- HiAnime (hianime / hianimes and mirrors) ----------
    // The watch page itself holds no video. Its own script asks:
    //   /ajax/v2/episode/servers?episodeId=N&mov_id=M  -> server list
    //   /ajax/v2/episode/sources?id=TOKEN              -> embed link
    //   <embed page>  ->  getSources?id=EMBEDID        -> real video
    //     (an m3u8 string, or an {HD,SD,HQ} map of mp4s) plus
    //     subtitle tracks (.srt/.vtt) on the soft-sub servers.
    // The app walks that same road and tries every server itself,
    // preferring one that carries subtitle files, so the person
    // never has to guess which selection works.

    private static class SubTrack {
        String file, label, kind;
        boolean def;
    }

    private static class Pick {
        String media;
        boolean mp4;
        List<SubTrack> captions = new ArrayList<>();
    }

    private static boolean isHiAnime(String url) {
        try {
            String host = new URL(url).getHost().toLowerCase();
            return host.contains("hianime");
        } catch (Exception e) {
            return false;
        }
    }

    private static String readTextRef(String url, String ua, String referer, int maxBytes) throws Exception {
        HttpURLConnection c = open(url, ua);
        if (referer != null) c.setRequestProperty("Referer", referer);
        c.setRequestProperty("X-Requested-With", "XMLHttpRequest");
        InputStream in = new BufferedInputStream(c.getInputStream());
        byte[] buf = new byte[8192];
        StringBuilder sb = new StringBuilder();
        int total = 0, n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) break;
            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        in.close();
        return sb.toString();
    }

    private static File downloadHiAnime(String pageUrl, File outDir, Progress progress) throws Exception {
        Matcher mm = Pattern.compile("/watch/[^/?#]*-(\\d+)").matcher(pageUrl);
        if (!mm.find()) throw new Exception("That HiAnime link has no show number in it.");
        String movieId = mm.group(1);
        String ep = null;
        Matcher em = Pattern.compile("/episode/(\\d+)").matcher(pageUrl);
        if (em.find()) ep = em.group(1);
        if (ep == null) {
            Matcher qm = Pattern.compile("[?&]ep=(\\d+)").matcher(pageUrl);
            if (qm.find()) ep = qm.group(1);
        }
        if (ep == null) ep = "1";
        String origin = new URL(pageUrl).getProtocol() + "://" + new URL(pageUrl).getHost();

        progress.onStatus("Reading the page...", -1);
        String html = readText(pageUrl, UA_DESKTOP, 3_000_000);
        String title = null;
        Matcher og = Pattern.compile("(?i)<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)").matcher(html);
        if (og.find()) title = cleanTitle(og.group(1));
        if (title == null || title.length() < 3) title = visibleTitle(html);
        if (title == null || title.length() < 3) title = "episode-" + ep;

        progress.onStatus("Asking the site for its servers...", -1);
        String serversJson = readTextRef(
            origin + "/ajax/v2/episode/servers?episodeId=" + ep + "&mov_id=" + movieId,
            UA_DESKTOP, pageUrl, 500_000);
        JSONObject sroot = new JSONObject(serversJson);
        StringBuilder shtml = new StringBuilder();
        Object htmlObj = sroot.opt("html");
        if (htmlObj instanceof JSONArray) {
            JSONArray arr = (JSONArray) htmlObj;
            for (int i = 0; i < arr.length(); i++) shtml.append(arr.optString(i));
        } else if (htmlObj instanceof String) {
            shtml.append((String) htmlObj);
        }
        // Server items: type (sub / ssub / dub), token, server id, name.
        List<String[]> servers = new ArrayList<>();
        Matcher sm = Pattern.compile(
            "server-item\" data-type=\"([^\"]+)\" data-id=\"([^\"]+)\" data-server-id=\"([^\"]+)\"[^>]*>\\s*<a[^>]*>([^<]+)")
            .matcher(shtml.toString());
        while (sm.find()) {
            servers.add(new String[]{sm.group(1), sm.group(2), sm.group(3), sm.group(4).trim()});
        }
        if (servers.isEmpty()) throw new Exception("The site offered no servers for that episode.");
        // Soft-sub first (it carries subtitle files), then dub, then sub.
        servers.sort((a, b) -> Integer.compare(hiRank(a[0]), hiRank(b[0])));

        Pick fallback = null;
        Pick fallbackCaps = null;
        for (String[] srv : servers) {
            String type = srv[0], token = srv[1], name = srv[3];
            progress.onStatus("Trying server " + name + "...", -1);
            try {
                String srcJson = readTextRef(
                    origin + "/ajax/v2/episode/sources?id=" + token,
                    UA_DESKTOP, pageUrl, 500_000);
                JSONObject src = new JSONObject(srcJson);
                Pick pick = pickFromSourcesJson(src, pageUrl);
                if (pick == null) {
                    String link = src.optString("link", "");
                    if (!link.isEmpty()) pick = resolveHiAnimeEmbed(link, pageUrl);
                }
                if (pick == null || pick.media == null) continue;
                // A plain mp4 file beats a stream: one file, plays
                // everywhere, no .ts the phone has to hunt an app for.
                // (The sub servers' mp4s carry their subtitles burned
                // into the picture; a pick that also has subtitle
                // files still gets them saved beside it.)
                if (pick.mp4) {
                    return finishHiAnime(pick, outDir, title, progress);
                }
                if (!pick.captions.isEmpty() && fallbackCaps == null) fallbackCaps = pick;
                if (fallback == null) fallback = pick;
            } catch (Exception e) {
                // This server failed; the next one gets its turn.
            }
        }
        if (fallbackCaps != null) return finishHiAnime(fallbackCaps, outDir, title, progress);
        if (fallback != null) return finishHiAnime(fallback, outDir, title, progress);
        throw new Exception("No server on that page gave a playable video.");
    }

    private static boolean isFileUrl(String url) {
        String clean = url.toLowerCase().split("[?#]")[0];
        return clean.endsWith(".mp4") || clean.endsWith(".mkv")
            || clean.endsWith(".webm") || clean.endsWith(".mov");
    }

    private static int hiRank(String type) {
        if ("ssub".equals(type)) return 0;
        if ("dub".equals(type)) return 1;
        if ("sub".equals(type)) return 2;
        return 3;
    }

    // A sources answer that already carries the goods (some servers).
    private static Pick pickFromSourcesJson(JSONObject src, String referer) {
        try {
            Object sources = src.opt("sources");
            Pick pick = new Pick();
            if (sources instanceof String && !((String) sources).isEmpty()) {
                pick.media = (String) sources;
            } else if (sources instanceof JSONObject) {
                pick.media = bestFromQualityMap((JSONObject) sources);
                pick.mp4 = true;
            } else if (sources instanceof JSONArray) {
                JSONArray arr = (JSONArray) sources;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) {
                        String f = o.optString("file", o.optString("url", ""));
                        if (!f.isEmpty()) { pick.media = f; break; }
                    }
                }
            }
            if (pick.media == null) return null;
            if (!pick.mp4) pick.mp4 = isFileUrl(pick.media);
            pick.captions = captionsFromTracks(src.optJSONArray("tracks"));
            return pick;
        } catch (Exception e) {
            return null;
        }
    }

    private static String bestFromQualityMap(JSONObject map) {
        for (String label : new String[]{"HD", "1080", "HQ", "720", "SD", "360"}) {
            JSONArray arr = map.optJSONArray(label);
            if (arr != null && arr.length() > 0) {
                String u = arr.optString(0, "");
                if (!u.isEmpty()) return u;
            }
        }
        java.util.Iterator<String> keys = map.keys();
        while (keys.hasNext()) {
            JSONArray arr = map.optJSONArray(keys.next());
            if (arr != null && arr.length() > 0) {
                String u = arr.optString(0, "");
                if (!u.isEmpty()) return u;
            }
        }
        return null;
    }

    private static List<SubTrack> captionsFromTracks(JSONArray tracks) {
        List<SubTrack> out = new ArrayList<>();
        if (tracks == null) return out;
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.optJSONObject(i);
            if (t == null) continue;
            String kind = t.optString("kind", "captions").toLowerCase();
            if (kind.contains("thumb")) continue;
            String f = t.optString("file", "");
            if (f.isEmpty()) continue;
            String fl = f.toLowerCase().split("[?#]")[0];
            if (!kind.contains("caption") && !kind.contains("subtitle")
                && !fl.endsWith(".srt") && !fl.endsWith(".vtt")) continue;
            SubTrack st = new SubTrack();
            st.file = f;
            st.label = t.optString("label", "");
            st.kind = kind;
            st.def = t.optBoolean("default", false);
            out.add(st);
        }
        return out;
    }

    private static Pick resolveHiAnimeEmbed(String link, String pageUrl) {
        try {
            if (isMediaUrl(link.toLowerCase())) {
                Pick p = new Pick();
                p.media = link;
                p.mp4 = isFileUrl(link);
                return p;
            }
            String html = readTextRef(link, UA_DESKTOP, pageUrl, 3_000_000);
            // The embed's own getSources call: data-id on the player div.
            Matcher dm = Pattern.compile("data-id=\"([0-9a-fA-F]{40,})\"").matcher(html);
            if (dm.find()) {
                String gsUrl = resolve(link, "getSources?id=" + dm.group(1));
                String gs = readTextRef(gsUrl, UA_DESKTOP, link, 500_000);
                Pick p = pickFromSourcesJson(new JSONObject(gs), link);
                if (p != null) return p;
            }
            // Plain embed: media and <track> tags in the page itself.
            String media = findMediaInHtml(html, link);
            if (media != null) {
                Pick p = new Pick();
                p.media = media;
                p.mp4 = isFileUrl(media);
                Matcher tm = Pattern.compile("(?i)<track[^>]+src=[\"']([^\"']+)[\"'][^>]*>").matcher(html);
                while (tm.find()) {
                    String tag = tm.group(0);
                    if (tag.toLowerCase().contains("thumb")) continue;
                    SubTrack st = new SubTrack();
                    st.file = resolve(link, tm.group(1).replace("&amp;", "&"));
                    Matcher lm = Pattern.compile("(?i)label=[\"']([^\"']*)").matcher(tag);
                    st.label = lm.find() ? lm.group(1) : "";
                    st.kind = "captions";
                    st.def = tag.toLowerCase().contains("default");
                    p.captions.add(st);
                }
                return p;
            }
        } catch (Exception e) {
            // fall through: this embed gave nothing
        }
        return null;
    }

    private static File finishHiAnime(Pick pick, File outDir, String title, Progress progress) throws Exception {
        File video = downloadMedia(pick.media, outDir, title, progress);
        if (!pick.captions.isEmpty()) {
            // English first; if there is no English, the site's default
            // track; if neither, the first caption track there is.
            List<SubTrack> chosen = new ArrayList<>();
            for (SubTrack t : pick.captions) {
                String l = t.label.toUpperCase();
                if (l.startsWith("ENG") || l.equals("EN") || l.contains("ENGLISH")) chosen.add(t);
            }
            if (chosen.isEmpty()) {
                for (SubTrack t : pick.captions) if (t.def) { chosen.add(t); break; }
            }
            if (chosen.isEmpty()) chosen.add(pick.captions.get(0));
            String base = video.getName();
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            int saved = 0;
            for (SubTrack t : chosen) {
                String fl = t.file.toLowerCase().split("[?#]")[0];
                String ext = fl.endsWith(".vtt") ? ".vtt" : ".srt";
                String name = base + (chosen.size() > 1 ? "." + sanitize(t.label) : "") + ext;
                try {
                    downloadSubtitleFile(t.file, new File(outDir, name));
                    saved++;
                } catch (Exception e) {
                    // The video is already saved; a lost sub file
                    // must not fail the whole download.
                }
            }
            if (saved > 0) progress.onStatus("Saved " + video.getName() + " + subtitles", 100);
        }
        return video;
    }

    private static void downloadSubtitleFile(String url, File dest) throws Exception {
        HttpURLConnection c = open(url, UA_DESKTOP);
        InputStream in = new BufferedInputStream(c.getInputStream());
        FileOutputStream out = new FileOutputStream(dest, false);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.close();
        in.close();
    }

    // ---------- YouTube ----------

    private static class YtClient {
        final String name, key, clientJson, ua, clientNum;
        final boolean cookies;
        YtClient(String name, String key, String clientJson, String ua, String clientNum, boolean cookies) {
            this.name = name; this.key = key; this.clientJson = clientJson;
            this.ua = ua; this.clientNum = clientNum; this.cookies = cookies;
        }
    }

    // Client identities refreshed 2026-12-11 against yt-dlp 2026.12.06.
    // Order matters: the older ANDROID still returns direct stream
    // URLs; newer clients answer SABR-only (no URLs) or bot-wall.
    // Cookie-carrying web/TV doors stand behind them for flagged IPs.
    private static final YtClient[] YT_CLIENTS = {
        new YtClient("ANDROID", "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
            "\"clientName\":\"ANDROID\",\"clientVersion\":\"20.10.38\",\"deviceMake\":\"Google\","
            + "\"deviceModel\":\"Pixel 8\",\"androidSdkVersion\":34,\"osName\":\"Android\","
            + "\"osVersion\":\"14\",\"hl\":\"en\",\"gl\":\"US\"",
            "com.google.android.youtube/20.10.38 (Linux; U; Android 14; Pixel 8) gzip", "3", false),
        new YtClient("IOS_PRODUCER", "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
            "\"clientName\":\"IOS_PRODUCER\",\"clientVersion\":\"0.147.945\",\"deviceMake\":\"Apple\","
            + "\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\","
            + "\"hl\":\"en\",\"gl\":\"US\"",
            "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)", "92", false),
        new YtClient("ANDROID_VR", "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
            "\"clientName\":\"ANDROID_VR\",\"clientVersion\":\"1.65.10\",\"deviceMake\":\"Oculus\","
            + "\"deviceModel\":\"Quest 3\",\"androidSdkVersion\":32,\"osName\":\"Android\","
            + "\"osVersion\":\"12L\",\"hl\":\"en\",\"gl\":\"US\"",
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip", "28", false),
        new YtClient("TVHTML5", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            "\"clientName\":\"TVHTML5\",\"clientVersion\":\"7.20260707.07.00\",\"hl\":\"en\",\"gl\":\"US\"",
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)", "7", true),
        new YtClient("WEB_EMBEDDED", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            "\"clientName\":\"WEB_EMBEDDED_PLAYER\",\"clientVersion\":\"2.20260708.00.00\",\"hl\":\"en\",\"gl\":\"US\"",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)", "56", true),
        new YtClient("MWEB", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            "\"clientName\":\"MWEB\",\"clientVersion\":\"2.20260708.05.00\",\"hl\":\"en\",\"gl\":\"US\"",
            "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)", "2", true),
    };

    private static JSONObject ytPlayer(String id, YtClient cl) throws Exception {
        String body = "{\"context\":{\"client\":{" + cl.clientJson + "}},\"videoId\":\"" + id + "\","
            + "\"playbackContext\":{\"contentPlaybackContext\":{\"signatureTimestamp\":20073}},"
            + "\"racyCheckOk\":true,\"contentCheckOk\":true}";
        HttpURLConnection c = (HttpURLConnection) new URL(
            "https://www.youtube.com/youtubei/v1/player?key=" + cl.key + "&prettyPrint=false").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("User-Agent", cl.ua);
        c.setRequestProperty("X-YouTube-Client-Name", cl.clientNum);
        String ver = "20.10.38";
        int vi = cl.clientJson.indexOf("clientVersion");
        if (vi >= 0) {
            int q1 = cl.clientJson.indexOf('"', vi);
            int q2 = q1 >= 0 ? cl.clientJson.indexOf('"', q1 + 1) : -1;
            int q3 = q2 >= 0 ? cl.clientJson.indexOf('"', q2 + 1) : -1;
            if (q3 > q2 && q2 >= 0) ver = cl.clientJson.substring(q2 + 1, q3);
        }
        c.setRequestProperty("X-YouTube-Client-Version", ver);
        if (cl.cookies && hasYtCookies()) {
            c.setRequestProperty("Cookie", ytCookies);
            c.setRequestProperty("Origin", "https://www.youtube.com");
            String sapisid = null;
            for (String part : ytCookies.split(";")) {
                String p = part.trim();
                if (p.startsWith("SAPISID=")) sapisid = p.substring(8);
                if (p.startsWith("__Secure-3PAPISID=") && sapisid == null) sapisid = p.substring(17);
            }
            if (sapisid != null) {
                long ts = System.currentTimeMillis() / 1000;
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                byte[] dig = md.digest((ts + " " + sapisid + " https://www.youtube.com")
                    .getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder();
                for (byte b : dig) hex.append(String.format("%02x", b));
                c.setRequestProperty("Authorization", "SAPISIDHASH " + ts + "_" + hex);
            }
        }
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes(StandardCharsets.UTF_8));
        os.close();
        int code = c.getResponseCode();
        InputStream stream = code == 200 ? c.getInputStream() : c.getErrorStream();
        String text = stream != null ? new String(readAll(stream), StandardCharsets.UTF_8) : "";
        if (code != 200) {
            throw new Exception("YouTube player answered " + code + " (" + cl.name + ")");
        }
        return new JSONObject(text);
    }

    private static File downloadYouTube(String id, File outDir, Progress progress) throws Exception {
        progress.onStatus("Asking YouTube for the video...", -1);
        StringBuilder reasons = new StringBuilder();
        boolean botWall = false;
        for (YtClient cl : YT_CLIENTS) {
            JSONObject root;
            try {
                root = ytPlayer(id, cl);
            } catch (Exception ex) {
                reasons.append(cl.name).append(": ").append(ex.getMessage()).append(" | ");
                continue;
            }
            JSONObject playability = root.optJSONObject("playabilityStatus");
            if (playability != null && !"OK".equals(playability.optString("status"))) {
                String reason = playability.optString("reason", "refused");
                if (reason.toLowerCase().contains("bot") || reason.toLowerCase().contains("sign in")) botWall = true;
                reasons.append(cl.name).append(": ").append(reason).append(" | ");
                continue;
            }
            JSONObject details = root.optJSONObject("videoDetails");
            String title = details != null ? details.optString("title", "youtube-" + id) : "youtube-" + id;
            JSONObject streaming = root.optJSONObject("streamingData");
            if (streaming == null) { reasons.append(cl.name).append(": no streams | "); continue; }
            String bestProgressive = null, bestVideo = null, bestAudio = null;
            long bestProgBitrate = -1, bestVideoBitrate = -1, bestAudioBitrate = -1;
            JSONArray formats = streaming.optJSONArray("formats");
            if (formats != null) {
                for (int i = 0; i < formats.length(); i++) {
                    JSONObject f = formats.getJSONObject(i);
                    String u = f.optString("url", "");
                    if (u.isEmpty()) continue;
                    long br2 = f.optLong("bitrate", 0);
                    if (br2 > bestProgBitrate) { bestProgBitrate = br2; bestProgressive = u; }
                }
            }
            JSONArray adaptive = streaming.optJSONArray("adaptiveFormats");
            if (adaptive != null) {
                for (int i = 0; i < adaptive.length(); i++) {
                    JSONObject f = adaptive.getJSONObject(i);
                    String u = f.optString("url", "");
                    String mime = f.optString("mimeType", "");
                    if (u.isEmpty()) continue;
                    long br2 = f.optLong("bitrate", 0);
                    if (mime.startsWith("video/mp4") && mime.contains("avc1") && br2 > bestVideoBitrate) {
                        bestVideoBitrate = br2; bestVideo = u;
                    } else if (mime.startsWith("audio/mp4") && br2 > bestAudioBitrate) {
                        bestAudioBitrate = br2; bestAudio = u;
                    }
                }
            }
            String base = sanitize(title);
            if (bestProgressive != null) {
                return downloadFile(bestProgressive, outDir, base + ".mp4", cl.ua, progress);
            }
            if (bestVideo != null && bestAudio != null) {
                progress.onStatus("Picture and sound come separate - fetching both...", -1);
                File vPart = downloadFile(bestVideo, outDir, base + ".picture.mp4", cl.ua, progress);
                File aPart = downloadFile(bestAudio, outDir, base + ".sound.mp4", cl.ua, progress);
                progress.onStatus("Joining picture and sound...", -1);
                File joined = new File(outDir, base + ".mp4");
                try {
                    Mux.mux(vPart, aPart, joined);
                    vPart.delete();
                    aPart.delete();
                    return joined;
                } catch (Exception muxErr) {
                    progress.onStatus("Join failed (" + muxErr.getMessage() + ") - keeping picture file.", -1);
                    return vPart;
                }
            }
            if (bestVideo != null) {
                progress.onStatus("Only a picture-only stream was offered - downloading it (no sound track).", -1);
                return downloadFile(bestVideo, outDir, base + ".mp4", cl.ua, progress);
            }
            reasons.append(cl.name).append(": streams locked (no direct URLs) | ");
        }
        String hint = botWall
            ? (hasYtCookies()
                ? " YouTube is flagging this connection even signed in - try again on Wi-Fi or later."
                : " YouTube wants sign-in to prove this is not a bot - use the YouTube sign-in button in the download pop-up, then retry.")
            : "";
        throw new Exception("YouTube refused this one." + hint + " Doors tried: " + reasons);
    }

    // ---------- media dispatch ----------

    private static File downloadMedia(String mediaUrl, File outDir, String titleHint, Progress progress) throws Exception {
        String lower = mediaUrl.toLowerCase().split("[?#]")[0];
        // Some hosts hide the .m3u8 in the query string (?t.m3u8&v.m3u8)
        // or leave the stream link bare with no extension at all. The
        // suffix check alone saved a 698-byte playlist as an .mp4, so:
        // .m3u8 anywhere in the link means HLS, and a bare link gets
        // sniffed for the playlist's #EXTM3U first line.
        if (mediaUrl.toLowerCase().contains(".m3u8") || looksLikeHls(mediaUrl)) {
            String name = sanitize(titleHint != null ? titleHint : nameFromUrl(mediaUrl, "video"));
            return downloadHls(mediaUrl, outDir, name, progress);
        }
        String ext = ".mp4";
        if (lower.endsWith(".webm")) ext = ".webm";
        else if (lower.endsWith(".mkv")) ext = ".mkv";
        else if (lower.endsWith(".mov")) ext = ".mov";
        else if (lower.endsWith(".ts")) ext = ".ts";
        String name = sanitize(titleHint != null ? titleHint : nameFromUrl(mediaUrl, "video")) + ext;
        return downloadFile(mediaUrl, outDir, name, UA_DESKTOP, progress);
    }

    private static boolean looksLikeHls(String url) {
        try {
            String lower = url.toLowerCase().split("[?#]")[0];
            if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mkv")
                || lower.endsWith(".mov") || lower.endsWith(".ts")) return false;
            HttpURLConnection c = open(url, UA_DESKTOP);
            InputStream in = new BufferedInputStream(c.getInputStream());
            byte[] b = new byte[7];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            in.close();
            c.disconnect();
            return off == b.length && "#EXTM3U".equals(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    private static String nameFromUrl(String url, String fallback) {
        try {
            String path = new URL(url).getPath();
            String tail = path.substring(path.lastIndexOf('/') + 1);
            int dot = tail.lastIndexOf('.');
            if (dot > 0) tail = tail.substring(0, dot);
            tail = java.net.URLDecoder.decode(tail, "UTF-8");
            return tail.isEmpty() ? fallback : tail;
        } catch (Exception e) {
            return fallback;
        }
    }

    // ---------- single file download: parallel chunks, resumable ----------

    private static final int CHUNKS = 8;

    public static File downloadFile(String url, File outDir, String fileName, String ua, Progress progress) throws Exception {
        File part = new File(outDir, fileName + ".part");
        File done = new File(outDir, fileName);
        // A .part from the single-pipe path (older build) finishes the old way.
        if (part.exists() && part.length() > 0) {
            return downloadFileSingle(url, outDir, fileName, ua, progress);
        }
        // Probe for range support and total size.
        long total = -1;
        HttpURLConnection probe = open(url, ua);
        probe.setRequestProperty("Range", "bytes=0-0");
        int pcode = probe.getResponseCode();
        if (pcode == HttpURLConnection.HTTP_PARTIAL) {
            String cr = probe.getHeaderField("Content-Range");
            if (cr != null && cr.contains("/")) {
                try { total = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim()); } catch (Exception ignored) {}
            }
        }
        try { probe.getInputStream().close(); } catch (Exception ignored) {}
        probe.disconnect();
        if (total < 8L * 1024 * 1024) {
            return downloadFileSingle(url, outDir, fileName, ua, progress);
        }
        final long totalF = total;
        long chunkSize = (total + CHUNKS - 1) / CHUNKS;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(CHUNKS);
        java.util.concurrent.atomic.AtomicLong doneBytes = new java.util.concurrent.atomic.AtomicLong(0);
        java.util.concurrent.atomic.AtomicReference<Exception> failure = new java.util.concurrent.atomic.AtomicReference<>();
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < CHUNKS; i++) {
            final int idx = i;
            final long startB = i * chunkSize;
            final long endB = Math.min(total, startB + chunkSize) - 1;
            if (startB > endB) break;
            futures.add(pool.submit(() -> {
                File cf = new File(outDir, fileName + ".chunk" + idx);
                long want = endB - startB + 1;
                java.util.concurrent.atomic.AtomicLong counted = new java.util.concurrent.atomic.AtomicLong(0);
                Exception last = null;
                for (int attempt = 1; attempt <= 3; attempt++) {
                    try {
                        long have = cf.exists() ? cf.length() : 0;
                        if (have >= want) { doneBytes.addAndGet(want - counted.get()); counted.set(want); return; }
                        doneBytes.addAndGet(have - counted.get());
                        counted.set(have);
                        HttpURLConnection c = open(url, ua);
                        c.setRequestProperty("Range", "bytes=" + (startB + have) + "-" + endB);
                        int code = c.getResponseCode();
                        if (code != HttpURLConnection.HTTP_PARTIAL) throw new Exception("Chunk server answered " + code);
                        InputStream in = new BufferedInputStream(c.getInputStream());
                        FileOutputStream out = new FileOutputStream(cf, have > 0);
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            have += n;
                            counted.addAndGet(n);
                            long d = doneBytes.addAndGet(n);
                            int pct = (int) Math.min(99, d * 100 / totalF);
                            progress.onStatus("Downloading " + fileName + " - " + mb(d) + " of " + mb(totalF), pct);
                        }
                        out.close();
                        in.close();
                        return;
                    } catch (Exception e) {
                        last = e;
                    }
                }
                failure.compareAndSet(null, last);
            }));
        }
        for (java.util.concurrent.Future<?> f : futures) f.get();
        pool.shutdown();
        if (failure.get() != null) throw failure.get();
        // Stitch the chunks together in order.
        FileOutputStream out = new FileOutputStream(part, false);
        byte[] buf = new byte[65536];
        for (int i = 0; i < CHUNKS; i++) {
            File cf = new File(outDir, fileName + ".chunk" + i);
            if (!cf.exists()) continue;
            java.io.FileInputStream in = new java.io.FileInputStream(cf);
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            cf.delete();
        }
        out.close();
        if (part.length() != total) throw new Exception("Pieces did not add up - try again, it will resume.");
        if (done.exists()) done.delete();
        if (!part.renameTo(done)) throw new Exception("Could not finish the file.");
        progress.onStatus("Saved " + fileName, 100);
        return done;
    }

    private static File downloadFileSingle(String url, File outDir, String fileName, String ua, Progress progress) throws Exception {
        File part = new File(outDir, fileName + ".part");
        File done = new File(outDir, fileName);
        long have = part.exists() ? part.length() : 0;
        HttpURLConnection c = open(url, ua);
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        int code = c.getResponseCode();
        boolean append = false;
        if (code == HttpURLConnection.HTTP_PARTIAL) append = true;
        else if (code == HttpURLConnection.HTTP_OK) { have = 0; append = false; }
        else throw new Exception("Server answered " + code + " for the video file.");
        long remote = c.getContentLengthLong();
        long total = remote > 0 ? (append ? have + remote : remote) : -1;
        InputStream in = new BufferedInputStream(c.getInputStream());
        FileOutputStream out = new FileOutputStream(part, append);
        byte[] buf = new byte[65536];
        int n;
        long lastReport = 0;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            have += n;
            if (have - lastReport > 1_000_000) {
                lastReport = have;
                int pct = total > 0 ? (int) (have * 100 / total) : -1;
                progress.onStatus("Downloading " + fileName + " - " + mb(have) + (total > 0 ? " of " + mb(total) : ""), pct);
            }
        }
        out.close();
        in.close();
        if (done.exists()) done.delete();
        if (!part.renameTo(done)) throw new Exception("Could not finish the file.");
        progress.onStatus("Saved " + fileName, 100);
        return done;
    }

    // ---------- HLS (m3u8) ----------

    private static File downloadHls(String playlistUrl, File outDir, String baseName, Progress progress) throws Exception {
        String text = readText(playlistUrl, UA_DESKTOP, 2_000_000);
        if (text.contains("#EXT-X-STREAM-INF")) {
            String best = null;
            long bestBw = -1;
            String[] lines = text.split("\n");
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                    long bw = 0;
                    Matcher m = Pattern.compile("BANDWIDTH=(\\d+)").matcher(lines[i]);
                    if (m.find()) bw = Long.parseLong(m.group(1));
                    for (int j = i + 1; j < lines.length; j++) {
                        String t = lines[j].trim();
                        if (!t.isEmpty() && !t.startsWith("#")) {
                            if (bw > bestBw) { bestBw = bw; best = resolve(playlistUrl, t); }
                            break;
                        }
                    }
                }
            }
            if (best != null) {
                playlistUrl = best;
                text = readText(playlistUrl, UA_DESKTOP, 2_000_000);
            }
        }
        List<String> segments = new ArrayList<>();
        String keyUri = null;
        String keyIv = null;
        boolean encrypted = false;
        long mediaSeq = 0;
        for (String raw : text.split("\n")) {
            String t = raw.trim();
            if (t.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try { mediaSeq = Long.parseLong(t.substring(22).trim()); } catch (Exception ignored) {}
            } else if (t.startsWith("#EXT-X-KEY:")) {
                if (t.contains("METHOD=AES-128")) {
                    encrypted = true;
                    Matcher km = Pattern.compile("URI=\"([^\"]+)\"").matcher(t);
                    if (km.find()) keyUri = resolve(playlistUrl, km.group(1));
                    Matcher im = Pattern.compile("IV=0x([0-9A-Fa-f]+)").matcher(t);
                    if (im.find()) keyIv = im.group(1);
                } else if (!t.contains("METHOD=NONE")) {
                    throw new Exception("This stream uses an encryption this app cannot open.");
                }
            } else if (!t.isEmpty() && !t.startsWith("#")) {
                segments.add(resolve(playlistUrl, t));
            }
        }
        if (segments.isEmpty()) throw new Exception("The playlist had no video pieces.");
        boolean fmp4 = segments.get(0).toLowerCase().contains(".mp4");
        File outFile = new File(outDir, baseName + (fmp4 ? ".mp4" : ".ts"));
        byte[] key = null;
        if (encrypted && keyUri != null) {
            HttpURLConnection kc = open(keyUri, UA_DESKTOP);
            InputStream kin = kc.getInputStream();
            key = new byte[16];
            int off = 0, r;
            while (off < 16 && (r = kin.read(key, off, 16 - off)) > 0) off += r;
            kin.close();
        }
        final byte[] keyF = key;
        final String keyIvF = keyIv;
        final long mediaSeqF = mediaSeq;
        File segDir = new File(outDir, baseName + ".segs");
        segDir.mkdirs();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.atomic.AtomicInteger doneCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<Exception> failure = new java.util.concurrent.atomic.AtomicReference<>();
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                try {
                    File segFile = new File(segDir, "seg-" + idx);
                    if (!segFile.exists()) {
                        File tmp = new File(segDir, "seg-" + idx + ".tmp");
                        HttpURLConnection c = open(segments.get(idx), UA_DESKTOP);
                        InputStream in = new BufferedInputStream(c.getInputStream());
                        if (keyF != null) {
                            byte[] seg = readAll(in);
                            byte[] iv;
                            if (keyIvF != null) {
                                iv = hexToBytes(keyIvF);
                            } else {
                                iv = new byte[16];
                                long seq = mediaSeqF + idx;
                                for (int b = 15; b >= 8; b--) { iv[b] = (byte) (seq & 0xFF); seq >>= 8; }
                            }
                            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyF, "AES"), new IvParameterSpec(iv));
                            byte[] plain = cipher.doFinal(seg);
                            FileOutputStream o = new FileOutputStream(tmp, false);
                            o.write(plain);
                            o.close();
                        } else {
                            FileOutputStream o = new FileOutputStream(tmp, false);
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                            o.close();
                            in.close();
                        }
                        if (!tmp.renameTo(segFile)) throw new Exception("Could not save a piece.");
                    }
                    int d = doneCount.incrementAndGet();
                    progress.onStatus("Downloading piece " + d + " of " + segments.size(), d * 100 / segments.size());
                } catch (Exception e) {
                    failure.compareAndSet(null, e);
                }
            }));
        }
        for (java.util.concurrent.Future<?> f : futures) f.get();
        pool.shutdown();
        if (failure.get() != null) throw failure.get();
        FileOutputStream out = new FileOutputStream(outFile, false);
        byte[] buf = new byte[65536];
        for (int i = 0; i < segments.size(); i++) {
            File segFile = new File(segDir, "seg-" + i);
            java.io.FileInputStream in = new java.io.FileInputStream(segFile);
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            segFile.delete();
        }
        out.close();
        segDir.delete();
        progress.onStatus("Saved " + outFile.getName(), 100);
        return outFile;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    private static byte[] hexToBytes(String hex) {
        if (hex.length() % 2 == 1) hex = "0" + hex;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        byte[] full = new byte[16];
        System.arraycopy(out, 0, full, Math.max(0, 16 - out.length), Math.min(16, out.length));
        return full;
    }

    private static String mb(long bytes) {
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        return String.format("%.2f GB", bytes / 1073741824.0);
    }
}
