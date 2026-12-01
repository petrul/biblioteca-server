package ro.editii.scriptorium.cache

import jakarta.persistence.FetchType
import org.junit.jupiter.api.Test
import org.springframework.cache.annotation.Cacheable
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import ro.editii.scriptorium.model.TeiDiv
import ro.editii.scriptorium.model.TeiElem
import ro.editii.scriptorium.service.DivService

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * Guards the production heap fix: full XML DOMs and work TOCs stay on disk,
 * and parsing them cannot pin a database connection while a crawler waits.
 */
class CacheSafetyTest {

    @Test
    void largeTreesAreNotRegisteredAsProcessMemoryCaches() {
        def caches = new CacheConf().cacheManager().cacheNames as Set

        assertFalse(caches.contains('node'))
        assertFalse(caches.contains('toc'))
    }

    @Test
    void nodeParsingRunsOutsideTheCallerTransactionAndIsNotCaffeineCached() {
        def method = DivService.getDeclaredMethod('getNode', TeiElem)
        def transaction = method.getAnnotation(Transactional)

        assertEquals(Propagation.NOT_SUPPORTED, transaction.propagation())
        assertNull(method.getAnnotation(Cacheable))
    }

    @Test
    void opusMetadataIsLoadedWithItsDivisionNotOneSelectEach() {
        // LAZY on this inverse one-to-one made Hibernate load it with one select
        // per division: a 391-division work took 170 ms by path instead of 35 (0.9.19).
        def field = TeiDiv.getDeclaredField('opusMetadata')

        assertEquals(FetchType.EAGER, field.getAnnotation(jakarta.persistence.OneToOne).fetch())
    }
}
