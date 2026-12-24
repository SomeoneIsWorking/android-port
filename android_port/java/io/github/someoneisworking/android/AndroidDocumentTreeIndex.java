package io.github.someoneisworking.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Cached relative-path index over one document tree.
 *
 * <p>A document tree names files by provider document IDs, and the only way from a path to an ID
 * is one child query per directory. This keeps each directory's listing once it has been queried,
 * so resolving a path costs memory lookups after the first visit. Any thread may call it: different
 * directories are queried at the same time, and callers that want one directory while it is being
 * queried share that query. Every mutation made through the
 * owning tree forgets the directory it changed; nothing else may change the tree while it is
 * mounted. Names are exact: case folding belongs to the consumer that needs it.</p>
 */
final class AndroidDocumentTreeIndex {
    /* Linux errno values: this class has no android.system.OsConstants. */
    static final int ENOENT = 2;
    static final int EIO = 5;
    static final int ENOTDIR = 20;
    static final int EINVAL = 22;

    static final class Entry {
        final String documentId;
        final String name;
        final boolean directory;
        final long size;
        final long lastModifiedMillis;

        Entry(String documentId, String name, boolean directory, long size, long lastModifiedMillis) {
            this.documentId = documentId;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.lastModifiedMillis = lastModifiedMillis;
        }
    }

    /** Called from several threads at once, for different directories. */
    interface Lister {
        List<Entry> children(String documentId) throws IOException;
    }

    /** A provider refusal carried with the errno the native caller receives. */
    static final class Failure extends IOException {
        final int errno;

        Failure(int errno, String message) {
            super(message);
            this.errno = errno;
        }
    }

    /**
     * One query of one directory, and its answer for every caller that wants it.
     *
     * <p>A query belongs to the map only until its directory is forgotten: whoever asks after that
     * finds nothing there and queries anew, and the old answer reaches only those who asked before.</p>
     */
    private static final class Listing {
        private Map<String, Entry> names;
        private Throwable failure;

        synchronized void answer(Map<String, Entry> answer, Throwable refusal) {
            names = answer;
            failure = refusal;
            notifyAll();
        }

        /** Not interruptible, as a provider query is not; the interrupt is kept for the caller. */
        synchronized Map<String, Entry> await() throws IOException {
            boolean interrupted = false;
            while (names == null && failure == null) {
                try {
                    wait();
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (names != null) return names;
            if (failure instanceof Failure) {
                Failure refused = new Failure(((Failure) failure).errno, failure.getMessage());
                refused.initCause(failure);
                throw refused;
            }
            throw new IOException("the directory query failed: " + failure, failure);
        }
    }

    private final Lister lister;
    private final Entry root;
    private final Map<String, Listing> listings = new HashMap<>();

    AndroidDocumentTreeIndex(String rootDocumentId, Lister lister) {
        if (rootDocumentId == null || lister == null) {
            throw new IllegalArgumentException("root document and lister are required");
        }
        this.lister = lister;
        this.root = new Entry(rootDocumentId, "", true, 0, 0);
    }

    /** Splits a tree-relative path; the empty path is the tree root. */
    static List<String> components(String relativePath) throws Failure {
        if (relativePath == null) throw new Failure(EINVAL, "path is required");
        List<String> parts = new ArrayList<>();
        if (relativePath.isEmpty()) return parts;
        for (String part : relativePath.split("/", -1)) {
            checkLeaf(part);
            parts.add(part);
        }
        return parts;
    }

    static void checkLeaf(String name) throws Failure {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new Failure(EINVAL, "unsafe tree name: " + name);
        }
    }

    static String parent(String relativePath) throws Failure {
        List<String> parts = components(relativePath);
        if (parts.isEmpty()) throw new Failure(EINVAL, "the tree root has no parent");
        return String.join("/", parts.subList(0, parts.size() - 1));
    }

    static String leaf(String relativePath) throws Failure {
        List<String> parts = components(relativePath);
        if (parts.isEmpty()) throw new Failure(EINVAL, "the tree root has no name");
        return parts.get(parts.size() - 1);
    }

    /** The entry at a path, or null when any component is absent. */
    Entry find(String relativePath) throws IOException {
        Entry current = root;
        for (String part : components(relativePath)) {
            if (!current.directory) return null;
            current = listing(current).get(part);
            if (current == null) return null;
        }
        return current;
    }

    /** The directory at a path, refusing a missing or non-directory entry. */
    Entry directory(String relativePath) throws IOException {
        Entry entry = find(relativePath);
        if (entry == null) throw new Failure(ENOENT, "no such directory: " + relativePath);
        if (!entry.directory) throw new Failure(ENOTDIR, "not a directory: " + relativePath);
        return entry;
    }

    List<Entry> list(String relativePath) throws IOException {
        return Collections.unmodifiableList(new ArrayList<>(listing(directory(relativePath)).values()));
    }

    /** Drops the cached listing of a directory after a name in it changed. */
    void forget(String relativeDirectory) throws IOException {
        Entry entry = find(relativeDirectory);
        if (entry == null) return;
        synchronized (listings) {
            listings.remove(entry.documentId);
        }
    }

    void clear() {
        synchronized (listings) {
            listings.clear();
        }
    }

    private Map<String, Entry> listing(Entry directory) throws IOException {
        Listing listing;
        boolean ours = false;
        synchronized (listings) {
            listing = listings.get(directory.documentId);
            if (listing == null) {
                listing = new Listing();
                listings.put(directory.documentId, listing);
                ours = true;
            }
        }
        if (!ours) return listing.await();
        try {
            Map<String, Entry> names = query(directory);
            listing.answer(names, null);
            return names;
        } catch (Throwable error) {
            /* Whatever ended the query, no caller is left waiting and the next one asks again. */
            synchronized (listings) {
                /* Map.remove(key, value) is newer than the oldest Android this runs on. */
                if (listings.get(directory.documentId) == listing) listings.remove(directory.documentId);
            }
            listing.answer(null, error);
            throw error;
        }
    }

    private Map<String, Entry> query(Entry directory) throws IOException {
        Map<String, Entry> names = new HashMap<>();
        for (Entry child : lister.children(directory.documentId)) {
            checkLeaf(child.name);
            if (names.put(child.name, child) != null) {
                throw new Failure(EIO, "provider listed one name twice: " + child.name);
            }
        }
        return names;
    }
}
