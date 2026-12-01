package ro.editii.scriptorium.cache

import editii.commons.xml.DomTool
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Node
import ro.editii.scriptorium.model.TeiDiv
import ro.editii.scriptorium.model.TeiFile

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.*

/** The parsed-subtree cache: stable keys, a memory tier bounded in bytes, per-file forgetting. */
class NodeCacheTest {

    @TempDir
    Path dir

    static TeiDiv div(long id, String filename, String xpath) {
        new TeiDiv(id: id, teiFile: new TeiFile(filename: filename), xpath: xpath)
    }

    static Node paragraph(String text) {
        def doc = DomTool.newDocument()
        def p = doc.createElement('p')
        p.appendChild(doc.createTextNode(text))
        p
    }

    NodeCache cache(long memoryMb = 1) {
        new NodeCache(new DiskCache(dir.toFile()), memoryMb)
    }

    @Test
    void keysAreStableAndTellEveryElementFileAndXpathApart() {
        def a = div(1L, 'eminescu.xml', '/div[1]')
        assertEquals(NodeCache.key(a), NodeCache.key(div(1L, 'eminescu.xml', '/div[1]')))
        // a file's metadata (title, timestamp) is no part of the key any more
        a.teiFile.title = 'Poezii'
        assertEquals(NodeCache.key(a), NodeCache.key(div(1L, 'eminescu.xml', '/div[1]')))
        def keys = [a, div(2L, 'eminescu.xml', '/div[1]'), div(1L, 'other.xml', '/div[1]'), div(1L, 'eminescu.xml', '/div[2]')]
                .collect { NodeCache.key(it) } as Set
        assertEquals(4, keys.size())
        assertTrue(NodeCache.key(a).startsWith(NodeCache.filePrefix('eminescu.xml') + '_'))
    }

    @Test
    void aStoredSubtreeComesBackFromMemoryOrDiskAsATreeOfItsOwn() {
        def c = cache()
        def key = NodeCache.key(div(1L, 'f.xml', '/div[1]'))
        assertNull(c.get(key))
        c.put(key, paragraph('Text'))
        def first = c.get(key), second = c.get(key)
        assertEquals('Text', first.textContent)
        assertNotSame(first, second)  // never the same DOM object for two requests
        // a new process: the memory tier is empty, the disk still has it
        assertEquals('Text', cache().get(key).textContent)
    }

    @Test
    void theMemoryTierStaysWithinItsBytesTheDiskKeepsEverything() {
        def c = cache(1)  // 1 MB
        def big = 'x' * 100_000
        def keys = (1..40).collect { NodeCache.key(div(it as long, 'f.xml', "/div[$it]")) }
        keys.each { c.put(it, paragraph(big)) }
        assertTrue(c.memoryWeight() <= 1024 * 1024, "memory tier holds ${c.memoryWeight()} bytes")
        keys.each { assertEquals(100_000, c.get(it).textContent.length()) }  // evicted ones from disk
    }

    @Test
    void anEntryTooDeepToReadBackIsAMissNotAFailedRequest() {
        def tooDeep = new DiskCache(dir.toFile()) {
            @Override
            Object getAt(Object key) { throw new StackOverflowError() }
        }
        assertNull(new NodeCache(tooDeep, 1).get(NodeCache.key(div(1L, 'f.xml', '/div[1]'))))
    }

    @Test
    void anEntryTooDeepToWriteIsNotCachedAndTheRequestStillGetsItsTree() {
        def tooDeep = new DiskCache(dir.toFile()) {
            @Override
            void putAt(Object key, Object value) { throw new StackOverflowError() }
        }
        def c = new NodeCache(tooDeep, 1)
        def key = NodeCache.key(div(1L, 'f.xml', '/div[1]'))
        c.put(key, paragraph('Text'))  // no exception: the request still gets its tree
        assertNull(c.get(key))
        assertEquals(0L, c.memoryWeight())
    }

    @Test
    void forgettingAFileRemovesItsSubtreesOnlyOnDiskAndInMemory() {
        def c = cache()
        def mine = NodeCache.key(div(1L, 'reimported.xml', '/div[1]'))
        def other = NodeCache.key(div(2L, 'kept.xml', '/div[1]'))
        c.put(mine, paragraph('old'))
        c.put(other, paragraph('kept'))
        assertEquals(1, c.forgetFile('reimported.xml'))
        assertNull(c.get(mine))
        assertEquals('kept', c.get(other).textContent)
    }
}
