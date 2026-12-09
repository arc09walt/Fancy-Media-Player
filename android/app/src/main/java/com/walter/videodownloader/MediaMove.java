package com.walter.videodownloader;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

public class MediaMove {

    public static String mimeFor(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".ts")) return "video/mp2t";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".srt")) return "application/x-subrip";
        if (n.endsWith(".vtt")) return "text/vtt";
        return "video/mp4";
    }

    // Move a finished file into the phone's shared Downloads folder.
    // Returns the name it landed under. Throws on failure (caller keeps the app-folder copy).
    public static String moveToDownloads(Context ctx, File src) throws Exception {
        String name = src.getName();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, mimeFor(name));
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("Android refused the Downloads entry.");
            try {
                OutputStream out = cr.openOutputStream(uri);
                InputStream in = new FileInputStream(src);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                out.close();
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, done, null, null);
            } catch (Exception e) {
                cr.delete(uri, null, null);
                throw e;
            }
            src.delete();
            return name;
        } else {
            File dstDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            dstDir.mkdirs();
            File dst = new File(dstDir, name);
            InputStream in = new FileInputStream(src);
            OutputStream out = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
            src.delete();
            return name;
        }
    }

    // Media files sitting in the shared Downloads folder that this
    // app does NOT hold - browser saves, other apps' leavings.
    // The take-in cleans these up too. Rows owned by the app are
    // excluded by Uri, so a same-named stray still shows (it is
    // exactly the duplicate the take-in exists to clear).
    public static List<String[]> listDownloadStrays(Context ctx, boolean audio) {
        List<String[]> rows = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            // Exclusion by name+size, the key the library is
            // counted by - Uri strings across collections never
            // matched, which listed the library as its own stray.
            java.util.Set<String> owned = ownedKeys(ctx);
            ContentResolver cr = ctx.getContentResolver();
            Uri collection = audio ? MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                                   : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            String nameCol = audio ? MediaStore.Audio.Media.DISPLAY_NAME
                                   : MediaStore.Video.Media.DISPLAY_NAME;
            String sizeCol = audio ? MediaStore.Audio.Media.SIZE
                                   : MediaStore.Video.Media.SIZE;
            String idCol = audio ? MediaStore.Audio.Media._ID
                                 : MediaStore.Video.Media._ID;
            String pathCol = audio ? MediaStore.Audio.Media.RELATIVE_PATH
                                   : MediaStore.Video.Media.RELATIVE_PATH;
            String[] proj = {nameCol, sizeCol, idCol};
            String sel = pathCol + " LIKE ?";
            String[] args = {Environment.DIRECTORY_DOWNLOADS + "/%"};
            try (Cursor c = cr.query(collection, proj, sel, args, nameCol + " ASC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        if (owned.contains(c.getString(0) + "|" + c.getLong(1))) continue;
                        Uri uri = android.content.ContentUris.withAppendedId(collection, c.getLong(2));
                        rows.add(new String[]{c.getString(0), String.valueOf(c.getLong(1)),
                            uri.toString()});
                    }
                }
            } catch (Exception ignored) {}
        }
        return rows;
    }

    // "name|size" keys of everything this app already holds in the
    // shared Downloads folder - the take-in checks a stray against
    // this before copying, so a file the library already has never
    // becomes a second copy.
    public static java.util.Set<String> ownedKeys(Context ctx) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (String[] r : listDownloads(ctx)) keys.add(r[0] + "|" + r[1]);
        return keys;
    }

    // Copy a media file in from its content Uri and seat it in the
    // shared Downloads folder under this app's ownership - the
    // app's library. Returns the new file's Uri. The original is
    // NOT touched here; removing it is the caller's step, behind
    // the system's own consent.
    public static Uri importUri(Context ctx, Uri src, String name) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, mimeFor(name));
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("Android refused the library entry for " + name);
        try {
            OutputStream out = cr.openOutputStream(uri);
            InputStream in = cr.openInputStream(src);
            if (in == null) throw new Exception("Could not read " + name);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (Exception e) {
            cr.delete(uri, null, null);
            throw e;
        }
        return uri;
    }

    // Names + sizes + content Uris of the audio files sitting in the
    // phone's Music folder, name order. This is the Jukebox's road -
    // the shelf read through MediaStore. Needs the music permission;
    // without it the query simply comes back empty.
    public static List<String[]> listMusic(Context ctx) {
        List<String[]> rows = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            String[] proj = {MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media._ID};
            String sel = MediaStore.Audio.Media.RELATIVE_PATH + " LIKE ?";
            String[] args = {Environment.DIRECTORY_MUSIC + "/%"};
            try (Cursor c = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj, sel, args,
                    MediaStore.Audio.Media.DISPLAY_NAME + " ASC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Uri uri = android.content.ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(2));
                        rows.add(new String[]{c.getString(0), String.valueOf(c.getLong(1)),
                            uri.toString()});
                    }
                }
            } catch (Exception ignored) {}
        }
        return rows;
    }

    // Names + sizes + content Uris of the video files sitting in the
    // phone's Movies folder, name order. Same MediaStore road as the
    // music shelf; needs the video permission.
    public static List<String[]> listMovies(Context ctx) {
        List<String[]> rows = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            String[] proj = {MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media._ID};
            String sel = MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?";
            String[] args = {Environment.DIRECTORY_MOVIES + "/%"};
            try (Cursor c = cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, sel, args,
                    MediaStore.Video.Media.DISPLAY_NAME + " ASC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Uri uri = android.content.ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(2));
                        rows.add(new String[]{c.getString(0), String.valueOf(c.getLong(1)),
                            uri.toString()});
                    }
                }
            } catch (Exception ignored) {}
        }
        return rows;
    }

    // Names + sizes + content Uris of this app's finished files in the
    // shared Downloads folder, newest first. The Uri is what the
    // built-in player plays from.
    public static List<String[]> listDownloads(Context ctx) {
        List<String[]> rows = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            String[] proj = {MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE,
                MediaStore.Downloads._ID};
            String sel = MediaStore.Downloads.RELATIVE_PATH + "=? AND " + MediaStore.Downloads.OWNER_PACKAGE_NAME + "=?";
            String[] args = {Environment.DIRECTORY_DOWNLOADS + "/", ctx.getPackageName()};
            try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel, args,
                    MediaStore.Downloads.DATE_ADDED + " DESC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Uri uri = android.content.ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(2));
                        rows.add(new String[]{c.getString(0), String.valueOf(c.getLong(1)),
                            uri.toString()});
                    }
                }
            } catch (Exception ignored) {}
        }
        return rows;
    }
}
