package com.vitalsoft.filestudio.services;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Groups file extensions into the few kinds the storage chart shows. */
public enum FileKinds {
    VIDEOS("Videos", "#d9534f", Set.of("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "mpg", "mpeg", "m2ts", "3gp")),
    IMAGES("Images", "#3b8ed0", Set.of("jpg", "jpeg", "png", "gif", "bmp", "tif", "tiff", "webp", "heic", "svg", "raw", "cr2", "nef", "psd", "ico")),
    AUDIO("Audio", "#8e6bbf", Set.of("mp3", "wav", "flac", "aac", "ogg", "m4a", "wma", "opus", "aiff", "mid")),
    DOCUMENTS("Documents", "#e0a030", Set.of("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "txt", "rtf", "md", "csv", "epub", "mobi")),
    ARCHIVES("Archives", "#4aa37a", Set.of("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "iso", "img", "dmg", "cab", "zst")),
    CODE("Code", "#3fb5b5", Set.of("java", "class", "jar", "go", "py", "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp", "cs", "rs", "rb", "php", "html", "css", "json", "xml", "yml", "yaml", "sh", "bat", "ps1", "sql", "kt", "swift", "o", "obj", "pyc", "dll", "so", "exe", "lock", "map")),
    OTHER("Other", "#8a8f98", Set.of());

    private static final Map<String, FileKinds> BY_EXTENSION = new java.util.HashMap<>();

    static {
        for (FileKinds kind : values()) {
            for (String ext : kind.extensions) {
                BY_EXTENSION.putIfAbsent(ext, kind);
            }
        }
    }

    private final String label;
    private final String color;
    private final Set<String> extensions;

    FileKinds(String label, String color, Set<String> extensions) {
        this.label = label;
        this.color = color;
        this.extensions = extensions;
    }

    public String label() {
        return label;
    }

    /** Slice colour; the legend also carries the name and size, so colour is never the only cue. */
    public String color() {
        return color;
    }

    /** The kind for an extension without the dot, in any case. "ts" is counted as code (TypeScript), not as a video transport stream. */
    public static FileKinds of(String extension) {
        return BY_EXTENSION.getOrDefault(extension.toLowerCase(Locale.ROOT), OTHER);
    }
}
