package ro.editii.scriptorium.cache

import groovy.transform.CompileStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.*

/**
 * A write that fails with an Error (a deep DOM overflowing the stack) leaves nothing behind.
 * Compiled statically: dynamic Groovy reads DiskCache.putAt as its subscript operator.
 */
@CompileStatic
class DiskCacheWriteFailureTest {

    @TempDir
    Path dir

    @Test
    void aFailedWriteLeavesNoEntryAndNoTemporaryFile() {
        def cache = new DiskCache(dir.toFile())
        assertThrows(StackOverflowError, { cache.putAt('key', new TooDeepToSerialize()) } as org.junit.jupiter.api.function.Executable)
        assertFalse(cache.has('key'))
        assertEquals(0, dir.toFile().list().length)
    }
}
