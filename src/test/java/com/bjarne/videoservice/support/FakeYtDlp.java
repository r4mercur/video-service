package com.bjarne.videoservice.support;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Stands in for yt-dlp in tests (CLAUDE.md 9.9) - real sites are no fit for CI: they change, rate
 * limit and block datacenter IPs. Runs as its own JVM via {@link #command}, so YtDlpRunner's
 * process handling is exercised for real. Behaviour is chosen by keywords in the URL:
 *
 * <ul>
 *   <li>{@code playlist} - a playlist; {@code toolong} - 2.5 h; {@code bot} - YouTube's bot check;</li>
 *   <li>{@code textfile} - metadata fine, but the "video" is a text file in HLS syntax;</li>
 *   <li>anything else - a 2-second clip, downloaded as a copy of the {@code fake.fixture} file.</li>
 * </ul>
 * With {@code fake.argsLog} set, every invocation's arguments are appended to that file.
 */
public final class FakeYtDlp {

    private FakeYtDlp() {
    }

    public static void main(String[] args) throws IOException {
        List<String> arguments = List.of(args);
        logArguments(arguments);

        if (arguments.contains("--dump-single-json")) {
            printMetadata(arguments.get(arguments.indexOf("--") + 1));
            return;
        }
        int loadInfo = arguments.indexOf("--load-info-json");
        if (loadInfo >= 0) {
            download(Path.of(arguments.get(loadInfo + 1)), arguments.get(arguments.indexOf("-o") + 1));
            return;
        }
        System.err.println("ERROR: FakeYtDlp: unexpected invocation " + arguments);
        System.exit(2);
    }

    /** The command that runs this class: same JVM binary, only the test classes on the class path. */
    public static List<String> command(Path fixture, Path argsLog) {
        String java = ProcessHandle.current().info().command().orElse("java");
        String classes;
        try {
            classes = Path.of(FakeYtDlp.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        List<String> command = new ArrayList<>(List.of(java, "-cp", classes));
        if (fixture != null) {
            command.add("-Dfake.fixture=" + fixture.toAbsolutePath());
        }
        if (argsLog != null) {
            command.add("-Dfake.argsLog=" + argsLog.toAbsolutePath());
        }
        command.add(FakeYtDlp.class.getName());
        return command;
    }

    private static void printMetadata(String url) {
        if (url.contains("bot")) {
            System.err.println("WARNING: [youtube] Falling back to generic n function search");
            System.err.println("ERROR: [youtube] fixture: Sign in to confirm you’re not a bot. "
                    + "Use --cookies-from-browser or --cookies for the authentication.");
            System.exit(1);
        }
        if (url.contains("playlist")) {
            System.out.println("{\"_type\": \"playlist\", \"title\": \"Fixture uploads\", \"entries\": []}");
            return;
        }
        double duration = url.contains("toolong") ? 9000 : 2.0;
        System.out.println("""
                {"_type": "video", "title": "Fixture clip", "uploader": "Fixture uploader",
                 "extractor_key": "Generic", "webpage_url": "%s", "webpage_url_domain": "203.0.113.10",
                 "duration": %s, "height": 240, "format_id": "mp4", "ext": "mp4"}
                """.formatted(url.replace("\\", "\\\\").replace("\"", "\\\""), duration));
    }

    private static void download(Path infoJson, String outputTemplate) throws IOException {
        Path target = Path.of(outputTemplate.replace("%(ext)s", "mp4"));
        if (Files.readString(infoJson).contains("textfile")) {
            Files.writeString(target, "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:1,\n/etc/passwd\n#EXT-X-ENDLIST\n");
        } else {
            Files.copy(Path.of(System.getProperty("fake.fixture")), target, StandardCopyOption.REPLACE_EXISTING);
        }
        long size = Files.size(target);
        System.out.println("[download] Destination: " + target);
        System.out.println("VSPROGRESS mp4 " + size / 2 + " " + size + " NA");
        System.out.println("VSPROGRESS mp4 " + size + " " + size + " NA");
        System.out.println("VSFILE " + target.toAbsolutePath());
    }

    private static void logArguments(List<String> arguments) throws IOException {
        String log = System.getProperty("fake.argsLog");
        if (log != null) {
            Files.writeString(Path.of(log), String.join("\u001f", arguments) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
