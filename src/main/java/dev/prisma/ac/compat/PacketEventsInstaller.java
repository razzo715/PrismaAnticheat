package dev.prisma.ac.compat;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;

/**
 * 0.12.1: if PacketEvents is missing, downloads it into {@code plugins/} (with {@code packetevents.autoInstall: true}).
 *
 * PrismaAC is compiled against PacketEvents 2.12.1 (the oldest supported) and tested with 2.14.0, the first that
 * supports Minecraft 26.3 (it supports 1.21.11 and 26.1-26.2 too): exactly 2.14.0 is downloaded, from the official
 * GitHub release, and the SHA-256 fingerprint of the file is checked before putting it in {@code plugins/}. A plugin
 * added while the server is starting is only loaded on the next startup: a restart is needed, just once. PacketEvents
 * stays a separate plugin (not inside PrismaAC): it is GPL-3.0, see THIRD-PARTY.md.
 *
 * This class uses nothing from PacketEvents: it must work precisely when it is missing.
 */
public final class PacketEventsInstaller {

    public static final String VERSION = "2.14.0";
    public static final String FILE_NAME = "packetevents-spigot-" + VERSION + ".jar";
    static final String URL = "https://github.com/retrooper/packetevents/releases/download/v" + VERSION + "/" + FILE_NAME;
    /** SHA-256 of packetevents-spigot-2.14.0.jar (5 723 413 bytes), the one PrismaAC is tested with. */
    static final String SHA256 = "060087c58ec268eae7dd0eb1f17ac3bea1eaadda1693414141ff64e506091bd7";
    static final int SIZE = 5_723_413;

    /** The downloader (on the bench a fake one, without network). */
    public interface Fetcher {
        byte[] get(String url, int maxBytes) throws IOException;
    }

    private PacketEventsInstaller() {
    }

    /**
     * Puts PacketEvents in {@code pluginsDir}. Downloads nothing if there is already a PacketEvents jar (which then
     * did not load for another reason: the message says so).
     *
     * @return what happened, in words, for the log
     */
    public static String install(File pluginsDir, Fetcher fetcher) throws IOException {
        if (pluginsDir == null || !pluginsDir.isDirectory()) {
            throw new IOException(dev.prisma.ac.gui.Lang.t("cartella dei plugin non trovata", "plugins folder not found"));
        }
        File[] present = pluginsDir.listFiles((dir, name) -> name.toLowerCase(java.util.Locale.ROOT).startsWith("packetevents")
                && name.toLowerCase(java.util.Locale.ROOT).endsWith(".jar"));
        if (present != null && present.length > 0) {
            return dev.prisma.ac.gui.Lang.t("in plugins/ c'e' gia' ", "plugins/ already contains ") + present[0].getName() + dev.prisma.ac.gui.Lang.t(" ma il server non l'ha caricato: guarda gli errori", " but the server did not load it: look for the errors")
                    + dev.prisma.ac.gui.Lang.t(" di PacketEvents piu' su nel log (versione sbagliata per questo server?)", " from PacketEvents further up in the log (wrong version for this server?)");
        }
        byte[] data = fetcher.get(URL, SIZE + 1);
        verify(data);
        File tmp = new File(pluginsDir, FILE_NAME + ".tmp");
        Files.write(tmp.toPath(), data);
        Files.move(tmp.toPath(), new File(pluginsDir, FILE_NAME).toPath(), StandardCopyOption.REPLACE_EXISTING);
        return "PacketEvents " + VERSION + dev.prisma.ac.gui.Lang.t(" scaricato da GitHub in plugins/", " downloaded from GitHub into plugins/") + FILE_NAME + dev.prisma.ac.gui.Lang.t(" (impronta controllata)", " (fingerprint checked)");
    }

    /** Size and SHA-256 of the release jar, otherwise an exception. */
    static void verify(byte[] data) throws IOException {
        if (data == null || data.length != SIZE) {
            throw new IOException(FILE_NAME + ": " + (data == null ? 0 : data.length) + dev.prisma.ac.gui.Lang.t(" byte invece di ", " bytes instead of ") + SIZE);
        }
        String sha = sha256(data);
        if (!sha.equals(SHA256)) {
            throw new IOException(FILE_NAME + dev.prisma.ac.gui.Lang.t(": impronta ", ": fingerprint ") + sha + dev.prisma.ac.gui.Lang.t(" diversa da quella della release ", " does not match the one of release ") + VERSION);
        }
    }

    public static String sha256(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** HTTPS GET following GitHub's redirects, at most maxBytes bytes. */
    public static byte[] httpGet(String url, int maxBytes) throws IOException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("User-Agent", "PrismaAC")
                .GET()
                .build();
        try {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException(dev.prisma.ac.gui.Lang.t("GitHub ha risposto ", "GitHub answered ") + response.statusCode());
                }
                return in.readNBytes(maxBytes);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(dev.prisma.ac.gui.Lang.t("download interrotto", "download interrupted"));
        } catch (IOException error) {
            String why = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            throw new IOException(dev.prisma.ac.gui.Lang.t("download da GitHub non riuscito (", "download from GitHub failed (") + why + ")", error);
        }
    }
}
