package com.autocarpet.carto;

import fi.dy.masa.litematica.data.DataManager;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.Locale;
import java.util.Set;

public final class SchematicQueue {
    private static final String PLATFORM_NAME = "momo制图平台.litematic";

    private SchematicQueue() {
    }

    static Path directory() {
        return DataManager.getSchematicsBaseDirectory().resolve("momomap");
    }

    public static void installPlatform() {
        try {
            installPlatform(directory());
        } catch (IOException failure) {
            LoggerFactory.getLogger(SchematicQueue.class).warn("无法安装制图平台投影", failure);
        }
    }

    static void installPlatform(Path queue) throws IOException {
        Path folder = Files.createDirectories(queue.resolve("platform"));
        Path target = folder.resolve(PLATFORM_NAME);
        if (Files.exists(target)) return;
        try (var resource = SchematicQueue.class.getResourceAsStream("/autocarpet/platform.litematic")) {
            if (resource == null) throw new IOException("缺少内置平台投影");
            Path temp = Files.createTempFile(folder, "platform-", ".tmp");
            try {
                try (var output = Files.newOutputStream(temp)) {
                    resource.transferTo(output);
                }
                try {
                    Files.move(temp, target);
                } catch (FileAlreadyExistsException ignored) {
                    // Another client sharing this directory installed it first.
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    // Only direct children are print jobs. The platform and archives have their own folders.
    static Candidate oldest(Path queue, Set<Path> skipped) throws IOException {
        Candidate oldest = null;
        try (var entries = Files.newDirectoryStream(queue)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".litematic")
                        || PLATFORM_NAME.equalsIgnoreCase(name) || skipped.contains(path)) continue;
                try {
                    var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attrs.isRegularFile()) continue;
                    var candidate = new Candidate(path, attrs.size(), attrs.lastModifiedTime(), attrs.creationTime());
                    if (oldest == null || Candidate.ORDER.compare(candidate, oldest) < 0) oldest = candidate;
                } catch (NoSuchFileException ignored) {
                    // Files can be moved while a scan is in progress.
                }
            }
        }
        return oldest;
    }

    static void archive(Path queue, Path file, String category) throws IOException {
        Path directory = Files.createDirectories(queue.resolve(category));
        String name = file.getFileName().toString();
        Path target = directory.resolve(name);
        for (int duplicate = 1; ; duplicate++) {
            try {
                Files.move(file, target);
                return;
            } catch (FileAlreadyExistsException ignored) {
                target = directory.resolve(duplicate + "-" + name);
            }
        }
    }

    record Candidate(Path path, long size, FileTime modified, FileTime created) {
        private static final Comparator<Candidate> ORDER = Comparator.comparing(Candidate::created)
                .thenComparing(Candidate::modified)
                .thenComparing(candidate -> candidate.path.toString(), String.CASE_INSENSITIVE_ORDER);
    }
}
