package com.vitalsoft.filestudio.modules;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * A folder tree read from JSON, for browsing without the original files. Reads
 * the v3 format ({@code type}) and the v2 format ({@code isDir}). Parsing uses
 * an explicit stack, so deep trees cannot overflow the call stack.
 */
public final class TreeSnapshot {
    private static final int MAX_NODES = 2_000_000;
    private static final int MAX_DEPTH = 1_000;

    public enum Kind { DIRECTORY, FILE, SYMLINK, OTHER }

    public static final class Node {
        private String name = "";
        private Kind kind;
        private boolean markedDirectory;
        private long size = -1;
        private long modified = -1;
        private String error;
        private Node parent;
        private final List<Node> children = new ArrayList<>(0);

        public String name() { return name; }
        public Kind kind() { return kind; }
        public boolean isDirectory() { return kind == Kind.DIRECTORY; }
        /** Bytes, or -1 if the snapshot has no sizes. */
        public long size() { return size; }
        /** Unix seconds, or -1. */
        public long modified() { return modified; }
        public String error() { return error; }
        public Node parent() { return parent; }
        public List<Node> children() { return Collections.unmodifiableList(children); }

        /** Path inside the tree, starting at the root's name. */
        public String path() {
            Deque<String> parts = new ArrayDeque<>();
            for (Node n = this; n != null; n = n.parent) {
                parts.addFirst(n.name);
            }
            return String.join("/", parts);
        }
    }

    private final Node root;
    private final int files;
    private final int directories;

    private TreeSnapshot(Node root, int files, int directories) {
        this.root = root;
        this.files = files;
        this.directories = directories;
    }

    public Node root() { return root; }
    public int files() { return files; }
    /** Including the root. */
    public int directories() { return directories; }

    public static TreeSnapshot load(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return read(reader);
        }
    }

    static TreeSnapshot read(Reader source) throws IOException {
        try (JsonReader in = new JsonReader(source)) {
            Deque<Node> open = new ArrayDeque<>();
            Node root = null;
            int count = 0;
            int files = 0;
            int directories = 0;
            in.beginObject();
            open.push(new Node());
            // Each node on the stack is an object being read; its "children" array may be open.
            Deque<Boolean> inChildren = new ArrayDeque<>();
            inChildren.push(false);
            while (!open.isEmpty()) {
                Node node = open.peek();
                if (inChildren.peek()) {
                    if (in.peek() == JsonToken.END_ARRAY) {
                        in.endArray();
                        inChildren.pop();
                        inChildren.push(false);
                    } else {
                        in.beginObject();
                        Node child = new Node();
                        child.parent = node;
                        node.children.add(child);
                        open.push(child);
                        inChildren.push(false);
                        require(open.size() <= MAX_DEPTH, "The tree is nested too deeply.");
                    }
                } else if (in.hasNext()) {
                    switch (in.nextName()) {
                        case "name" -> node.name = in.nextString();
                        case "type" -> node.kind = kind(in.nextString());
                        case "isDir" -> node.markedDirectory = in.nextBoolean();
                        case "size" -> node.size = in.nextLong();
                        case "modified" -> node.modified = in.nextLong();
                        case "error" -> node.error = in.nextString();
                        case "children" -> {
                            if (in.peek() == JsonToken.NULL) {
                                in.nextNull();
                            } else {
                                in.beginArray();
                                inChildren.pop();
                                inChildren.push(true);
                            }
                        }
                        default -> in.skipValue();
                    }
                } else {
                    in.endObject();
                    open.pop();
                    inChildren.pop();
                    require(!node.name.isEmpty(), "A tree entry has no name; this is not a tree file.");
                    if (node.kind == null) {
                        // v2 files: empty folders were written with isDir false and cannot be told apart.
                        node.kind = node.markedDirectory || !node.children.isEmpty() ? Kind.DIRECTORY : Kind.FILE;
                    }
                    if (node.isDirectory()) {
                        directories++;
                    } else {
                        files++;
                    }
                    require(++count <= MAX_NODES, "The tree has too many entries to browse.");
                    root = node;
                }
            }
            require(root != null && root.isDirectory(), "The file does not describe a folder.");
            return new TreeSnapshot(root, files, directories);
        } catch (IllegalStateException | NumberFormatException e) {
            throw new IOException("This is not a valid tree file.", e);
        }
    }

    /** Case-insensitive name search across the whole tree. */
    public List<Node> search(String text, int limit) {
        String needle = text.toLowerCase(Locale.ROOT);
        List<Node> found = new ArrayList<>();
        Deque<Node> queue = new ArrayDeque<>(root.children);
        while (!queue.isEmpty() && found.size() < limit) {
            Node node = queue.removeFirst();
            if (node.name.toLowerCase(Locale.ROOT).contains(needle)) {
                found.add(node);
            }
            queue.addAll(node.children);
        }
        return found;
    }

    private static Kind kind(String type) {
        return switch (type) {
            case "directory" -> Kind.DIRECTORY;
            case "file" -> Kind.FILE;
            case "symlink" -> Kind.SYMLINK;
            default -> Kind.OTHER;
        };
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) {
            throw new IOException(message);
        }
    }
}
