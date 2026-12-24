package io.github.someoneisworking.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class AndroidDocumentTreeIndexTest {
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private static void refused(String path, int errno) {
        try {
            AndroidDocumentTreeIndex.components(path);
        } catch (AndroidDocumentTreeIndex.Failure expected) {
            check(expected.errno == errno, "wrong errno for " + path);
            return;
        }
        throw new AssertionError("unsafe path was accepted: " + path);
    }

    /** A provider whose listings are counted, so caching is observable. */
    private static final class Provider implements AndroidDocumentTreeIndex.Lister {
        final Map<String, List<AndroidDocumentTreeIndex.Entry>> children = new HashMap<>();
        final Map<String, Integer> queries = new HashMap<>();

        void add(String parent, String id, String name, boolean directory, long size) {
            children.computeIfAbsent(parent, key -> new ArrayList<>())
                    .add(new AndroidDocumentTreeIndex.Entry(id, name, directory, size, 7));
        }

        @Override
        public List<AndroidDocumentTreeIndex.Entry> children(String documentId) {
            queries.merge(documentId, 1, Integer::sum);
            return new ArrayList<>(children.getOrDefault(documentId, List.of()));
        }
    }

    /** One provider query a test answers when it wants to. */
    private static final class Query {
        final String documentId;
        final CompletableFuture<List<AndroidDocumentTreeIndex.Entry>> answer = new CompletableFuture<>();

        Query(String documentId) {
            this.documentId = documentId;
        }

        void names(String... names) {
            List<AndroidDocumentTreeIndex.Entry> entries = new ArrayList<>();
            for (String name : names) {
                entries.add(new AndroidDocumentTreeIndex.Entry(name, name, !name.contains("."), 0, 0));
            }
            answer.complete(entries);
        }
    }

    /** A provider that answers nothing by itself: a test takes each query and holds it. */
    private static final class HeldProvider implements AndroidDocumentTreeIndex.Lister {
        final BlockingQueue<Query> asked = new LinkedBlockingQueue<>();

        @Override
        public List<AndroidDocumentTreeIndex.Entry> children(String documentId) throws IOException {
            Query query = new Query(documentId);
            asked.add(query);
            try {
                return query.answer.join();
            } catch (java.util.concurrent.CompletionException error) {
                if (error.getCause() instanceof IOException) throw (IOException) error.getCause();
                if (error.getCause() instanceof Error) throw (Error) error.getCause();
                throw error;
            }
        }

        Query next() throws InterruptedException {
            Query query = asked.poll(20, TimeUnit.SECONDS);
            check(query != null, "the provider was not asked");
            return query;
        }
    }

    /** A lookup on a thread of its own: "found", "absent" or "errno N". */
    private static final class Caller {
        final CompletableFuture<String> result = new CompletableFuture<>();
        final Thread thread;

        Caller(AndroidDocumentTreeIndex index, String path) {
            thread = new Thread(() -> {
                try {
                    result.complete((index.find(path) == null ? "absent" : "found")
                            + (Thread.currentThread().isInterrupted() ? ", interrupted" : ""));
                } catch (AndroidDocumentTreeIndex.Failure error) {
                    result.complete("errno " + error.errno);
                } catch (Throwable error) {
                    result.complete(error.getClass().getSimpleName());
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        void waits() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (thread.getState() != Thread.State.WAITING) {
                check(thread.isAlive() && System.nanoTime() < deadline, "the caller did not wait");
                Thread.onSpinWait();
            }
        }

        void answers(String expected, String reason) throws Exception {
            String answer = result.get(20, TimeUnit.SECONDS);
            check(answer.equals(expected), reason + ": " + answer);
        }
    }

    /** A tree whose root holds the directories "a" and "b", already listed. */
    private static AndroidDocumentTreeIndex listedRoot(HeldProvider provider) throws Exception {
        AndroidDocumentTreeIndex index = new AndroidDocumentTreeIndex("root", provider);
        Caller first = new Caller(index, "a");
        provider.next().names("a", "b");
        first.answers("found", "the root was not listed");
        return index;
    }

    private static void checkConcurrentQueries() throws Exception {
        HeldProvider provider = new HeldProvider();
        AndroidDocumentTreeIndex index = listedRoot(provider);
        Caller inA = new Caller(index, "a/1.igb");
        Query a = provider.next();
        Caller inB = new Caller(index, "b/2.igb");
        Query b = provider.next();
        check(a.documentId.equals("a") && b.documentId.equals("b"), "two directories did not overlap");
        Caller alsoInA = new Caller(index, "a/missing.igb");
        alsoInA.waits();
        check(provider.asked.isEmpty(), "a directory being queried was asked for again");
        b.names("2.igb");
        inB.answers("found", "a directory waited for another one's query");
        a.names("1.igb");
        inA.answers("found", "the querying caller");
        alsoInA.answers("absent", "the caller that shared the query");
    }

    private static void checkForgottenWhileQueried(boolean everything) throws Exception {
        HeldProvider provider = new HeldProvider();
        AndroidDocumentTreeIndex index = listedRoot(provider);
        Caller before = new Caller(index, "a/new.igb");
        Query old = provider.next();
        if (everything) {
            index.clear();
        } else {
            index.forget("a");
        }
        Caller after = new Caller(index, "a/new.igb");
        if (everything) provider.next().names("a", "b");
        Query fresh = provider.next();
        check(fresh.documentId.equals("a"), "a caller after the change joined the old query");
        fresh.names("new.igb");
        after.answers("found", "the caller after the change");
        old.names();
        before.answers("absent", "the caller before the change");
        check(index.find("a/new.igb") != null, "the old answer replaced the new one");
        check(provider.asked.isEmpty(), "the new answer was not kept");

        /* The old answer arriving first is not kept either. */
        index.forget("b");
        Caller early = new Caller(index, "b/new.igb");
        old = provider.next();
        index.forget("b");
        old.names();
        early.answers("absent", "the caller before the second change");
        Caller late = new Caller(index, "b/new.igb");
        provider.next().names("new.igb");
        late.answers("found", "an answer from before the change was kept");
    }

    private static void checkFailedQuery(Throwable error, String answer) throws Exception {
        HeldProvider provider = new HeldProvider();
        AndroidDocumentTreeIndex index = listedRoot(provider);
        Caller asking = new Caller(index, "a/1.igb");
        Query query = provider.next();
        Caller waiting = new Caller(index, "a/1.igb");
        waiting.waits();
        query.answer.completeExceptionally(error);
        waiting.answers(answer, "the caller waiting on a failed query");
        String asked = asking.result.get(20, TimeUnit.SECONDS);
        check(asked.equals(answer) || asked.equals(error.getClass().getSimpleName()),
                "the caller whose query failed: " + asked);
        Caller again = new Caller(index, "a/1.igb");
        provider.next().names("1.igb");
        again.answers("found", "a failed query left something behind");
    }

    private static void checkInterruptedCallers() throws Exception {
        HeldProvider provider = new HeldProvider();
        AndroidDocumentTreeIndex index = listedRoot(provider);
        Caller asking = new Caller(index, "a/1.igb");
        Query query = provider.next();
        Caller waiting = new Caller(index, "a/1.igb");
        waiting.waits();
        asking.thread.interrupt();
        waiting.thread.interrupt();
        query.names("1.igb");
        waiting.answers("found, interrupted", "an interrupted caller that waited");
        asking.answers("found, interrupted", "an interrupted caller that asked");
    }

    public static void main(String[] args) throws Exception {
        checkConcurrentQueries();
        checkForgottenWhileQueried(false);
        checkForgottenWhileQueried(true);
        checkFailedQuery(new AndroidDocumentTreeIndex.Failure(13, "revoked"), "errno 13");
        checkFailedQuery(new OutOfMemoryError("a query that dies"), "IOException");
        checkInterruptedCallers();

        check(AndroidDocumentTreeIndex.components("").isEmpty(), "empty path is not the root");
        check(AndroidDocumentTreeIndex.components("game/Data/a.igb")
                .equals(Arrays.asList("game", "Data", "a.igb")), "components split wrongly");
        check(AndroidDocumentTreeIndex.parent("game/Data/a.igb").equals("game/Data"), "parent");
        check(AndroidDocumentTreeIndex.parent("game").isEmpty(), "top-level parent is the root");
        check(AndroidDocumentTreeIndex.leaf("game/Data/a.igb").equals("a.igb"), "leaf");
        refused("game/../user", AndroidDocumentTreeIndex.EINVAL);
        refused("/game", AndroidDocumentTreeIndex.EINVAL);
        refused("game//Data", AndroidDocumentTreeIndex.EINVAL);
        refused("game\\Data", AndroidDocumentTreeIndex.EINVAL);
        refused(".", AndroidDocumentTreeIndex.EINVAL);

        Provider provider = new Provider();
        provider.add("root", "g", "game", true, 0);
        provider.add("root", "u", "user", true, 0);
        provider.add("g", "exe", "XMen2.exe", false, 4096);
        provider.add("g", "d", "Data", true, 0);
        provider.add("d", "a", "a.igb", false, 10);
        AndroidDocumentTreeIndex index = new AndroidDocumentTreeIndex("root", provider);

        AndroidDocumentTreeIndex.Entry exe = index.find("game/XMen2.exe");
        check(exe != null && exe.documentId.equals("exe") && exe.size == 4096 && !exe.directory,
                "file entry was not resolved");
        check(index.find("game/xmen2.exe") == null, "the index folded case");
        check(index.find("game/XMen2.exe/inside") == null, "a file was treated as a directory");
        check(index.find("game/Missing/a.igb") == null, "a missing directory resolved");
        check(index.find("").directory, "the root is not a directory");
        index.find("game/Data/a.igb");
        index.find("game/Data/a.igb");
        check(provider.queries.get("g") == 1 && provider.queries.get("d") == 1,
                "a cached directory was queried again");
        check(index.list("game").size() == 2, "directory listing is incomplete");

        try {
            index.directory("game/XMen2.exe");
            throw new AssertionError("a file was listed as a directory");
        } catch (AndroidDocumentTreeIndex.Failure expected) {
            check(expected.errno == AndroidDocumentTreeIndex.ENOTDIR, "wrong errno for a file listing");
        }
        try {
            index.list("game/Nothing");
            throw new AssertionError("a missing directory was listed");
        } catch (AndroidDocumentTreeIndex.Failure expected) {
            check(expected.errno == AndroidDocumentTreeIndex.ENOENT, "wrong errno for a missing listing");
        }

        check(index.find("user/x2native.conf") == null, "an absent file resolved");
        provider.add("u", "s", "x2native.conf", false, 3);
        check(index.find("user/x2native.conf") == null, "a cached listing saw a later change");
        index.forget("user");
        check(index.find("user/x2native.conf") != null, "forget did not re-query the directory");
        check(provider.queries.get("u") == 2, "forget re-queried the wrong number of times");
        index.clear();
        index.find("game/Data/a.igb");
        check(provider.queries.get("g") == 2 && provider.queries.get("d") == 2, "clear kept listings");

        Provider duplicate = new Provider();
        duplicate.add("root", "one", "Save", true, 0);
        duplicate.add("root", "two", "Save", true, 0);
        try {
            new AndroidDocumentTreeIndex("root", duplicate).find("Save");
            throw new AssertionError("a duplicated name was indexed");
        } catch (AndroidDocumentTreeIndex.Failure expected) {
            check(expected.errno == AndroidDocumentTreeIndex.EIO, "wrong errno for a duplicate");
        }
        Provider unsafe = new Provider();
        unsafe.add("root", "bad", "../escape", false, 0);
        try {
            new AndroidDocumentTreeIndex("root", unsafe).find("anything");
            throw new AssertionError("an unsafe provider name was indexed");
        } catch (AndroidDocumentTreeIndex.Failure expected) {
            check(expected.errno == AndroidDocumentTreeIndex.EINVAL, "wrong errno for an unsafe name");
        }
        System.out.println("AndroidDocumentTreeIndex: path, cache, invalidation, concurrency and refusal contracts hold");
    }
}
