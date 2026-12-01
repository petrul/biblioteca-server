package ro.editii.scriptorium.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import editii.commons.xml.DomTool;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.w3c.dom.Node;
import ro.editii.scriptorium.model.TeiElem;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Parsed XML subtrees of divisions (DivService.getNode): a small memory tier
 * bounded in bytes in front of the serialized disk cache.
 *
 * The memory tier is weighed by each entry's estimated heap size (twice its
 * serialized size), so its budget
 * holds whatever mix of small chapters and whole works the readers ask for -
 * a count bound (the old 5,000-entry Caffeine "node" cache) let a crawler
 * fill the heap with whole-work trees.
 *
 * Keys are stable and collision-free: a digest of the TEI file's name, then a
 * digest of the element's id, file and xpath. The old key, the element's
 * 32-bit hashCode, changed with every reimport (new ids) and could collide;
 * reimports left their old entries behind (68 of production's 77 GB were
 * duplicates). Now a reimport forgets its file's entries ({@link #forgetFile}),
 * found by their file prefix.
 */
@Component @Log4j2
public class NodeCache {

    static final int FILE_PREFIX_CHARS = 16;

    record Entry(Node node, int weight) {}

    final DiskCache disk;
    final Cache<String, Entry> memory;
    final long memoryBytes;

    public NodeCache(@Qualifier(CacheConf.CACHE_NODE) DiskCache disk,
                     @Value("${cache.node.memory-mb:256}") long memoryMb) {
        this.disk = disk;
        this.memoryBytes = memoryMb * 1024 * 1024;
        this.memory = Caffeine.newBuilder()
                .maximumWeight(this.memoryBytes)
                .weigher((String key, Entry entry) -> entry.weight())
                .build();
        log.info("node cache: {} MB in memory, in front of the disk cache", memoryMb);
    }

    /** The cache key of an element's parsed subtree. */
    public static String key(TeiElem elem) {
        final String filename = elem.getTeiFile() != null ? elem.getTeiFile().getFilename() : "";
        return filePrefix(filename) + "_" + sha256(elem.getId() + "\u0000" + filename + "\u0000" + elem.getXpath());
    }

    static String filePrefix(String filename) {
        return sha256(filename == null ? "" : filename).substring(0, FILE_PREFIX_CHARS);
    }

    /**
     * The subtree, from memory or disk (then kept in memory too); null when neither has it.
     *
     * Every caller gets its own tree: a memory hit is a deep copy (made one at a time per
     * entry), as a disk hit is a fresh deserialization. Xerces DOM nodes are not safe for
     * concurrent readers (they update internal caches while navigating), so the kept tree
     * itself is never handed out.
     */
    public Node get(String key) {
        final Entry inMemory = this.memory.getIfPresent(key);
        if (inMemory != null)
            return copy(inMemory);
        final Object onDisk;
        try {
            onDisk = this.disk.getAt(key);
        } catch (StackOverflowError tooDeep) {
            // Java deserialization recurses along a DOM's sibling links: a whole work's
            // tree can need more stack than the thread has. A miss, not a failed request:
            // the caller parses the TEI again.
            log.warn("node cache: entry {} ({} bytes) is too deep to read back, parsed again",
                    key, this.disk.sizeOf(key));
            return null;
        }
        if (!(onDisk instanceof Node node))
            return null;
        this.remember(key, node);
        return DomTool.deepCopy(node);
    }

    /**
     * Stores the subtree; the caller keeps using {@code node}, the memory tier keeps a copy.
     * A subtree too deep to serialize on this thread's stack is not cached at all (the
     * request it was parsed for still gets it): it is parsed again when asked for.
     */
    public void put(String key, Node node) {
        try {
            this.disk.putAt(key, node);
        } catch (StackOverflowError tooDeep) {
            log.warn("node cache: entry {} is too deep to serialize, not cached", key);
            return;
        }
        this.remember(key, DomTool.deepCopy(node));
    }

    private static Node copy(Entry entry) {
        synchronized (entry) {
            return DomTool.deepCopy(entry.node());
        }
    }

    /** Forgets every subtree of a TEI file, on disk and in memory (the file was reimported or removed). */
    public int forgetFile(String filename) {
        final String prefix = filePrefix(filename) + "_";
        this.memory.asMap().keySet().removeIf(k -> k.startsWith(prefix));
        return this.disk.removeByPrefix(prefix);
    }

    /** Forgets every subtree (all caches wiped). */
    public void clearMemory() {
        this.memory.invalidateAll();
    }

    /**
     * In memory a DOM weighs about 1.7 times its serialized size (measured: a 256 MB
     * budget of serialized sizes kept 426 MB of heap); entries are weighed at twice it,
     * so the budget is heap.
     */
    static final int HEAP_PER_SERIALIZED_BYTE = 2;

    private void remember(String key, Node node) {
        final long weight = this.disk.sizeOf(key) * HEAP_PER_SERIALIZED_BYTE;
        // An entry larger than a quarter of the budget would only evict everything else.
        if (weight <= 0 || weight > this.memoryBytes / 4)
            return;
        this.memory.put(key, new Entry(node, (int) Math.min(weight, Integer.MAX_VALUE)));
    }

    /** Heap bytes the memory tier holds now, as weighed. */
    public long memoryWeight() {
        this.memory.cleanUp();
        return this.memory.policy().eviction().map(e -> e.weightedSize().orElse(0L)).orElse(0L);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
