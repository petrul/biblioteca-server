package ro.editii.scriptorium.service;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import editii.commons.xml.TeiDocument;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.data.rest.webmvc.ResourceNotFoundException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.w3c.dom.Node;
import ro.editii.scriptorium.Util;
import ro.editii.scriptorium.cache.CacheConf;
import ro.editii.scriptorium.cache.NodeCache;
import ro.editii.scriptorium.cache.DiskCache;
import ro.editii.scriptorium.dao.TeiDivRepository;
import ro.editii.scriptorium.dao.TeiFileRepository;
import ro.editii.scriptorium.model.TeiDiv;
import ro.editii.scriptorium.model.TeiElem;
import ro.editii.scriptorium.rest.RestUtil;
import ro.editii.scriptorium.tei.TeiRepo;
import ro.editii.scriptorium.toc.Toc;

import java.util.ArrayList;
import java.util.List;
import editii.commons.xml.DomTool;
import java.util.Optional;

@Service @Log4j2 @RequiredArgsConstructor
public class DivService {

    final TeiDivRepository teiDivRepository;
    final TeiFileRepository teiFileRepository;
    final TeiRepo teiRepo;

    @PersistenceContext
    EntityManager entityManager;

    @Autowired @Qualifier(CacheConf.CACHE_TOC)
    DiskCache cacheToc;

    @Autowired(required = false)
    NodeCache nodeCache;

    @Autowired @Qualifier(CacheConf.CACHE_BINARY_OBJECT)
    DiskCache cacheBinaryObject;

    @Autowired
    CacheManager cacheManager;

    /** path -> id of the persisted element it resolves to (see getByPath). */
    static final String CACHE_ELEM_ID_BY_PATH = "tei_elem_id_by_path";

    public List<TeiDiv> getOpera(String authorStrid) {
        return this.teiDivRepository.findOperaForAuthorStrId(authorStrid);
    }

    /** Loads the TOC from the serialized disk cache, building it once per work on a cold miss. */
    @Transactional
    public Toc getToc(long opId) {
        final Object cached = this.cacheToc.getAt(opId);
        if (cached != null)
            return (Toc) cached;

        // One build per work at a time: concurrent requests for a work whose
        // TOC is missing (crawlers, a cold cache) wait for the build in flight
        // instead of each running their own (thread dumps showed five at once).
        final CompletableFuture<Toc> mine = new CompletableFuture<>();
        final CompletableFuture<Toc> inFlight = this.tocBuilds.putIfAbsent(opId, mine);
        if (inFlight != null) {
            try {
                return inFlight.get(2, TimeUnit.MINUTES);
            } catch (Exception e) {
                log.warn("waiting for the TOC of {} failed ({}), building it here", opId, e.toString());
                return this.buildToc(opId);
            }
        }
        try {
            final Toc toc = this.buildToc(opId);
            mine.complete(toc);
            return toc;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            this.tocBuilds.remove(opId, mine);
        }
    }

    /** Builds a work's TOC in one query (Toc.fromRows) and stores it in the disk cache. */
    private Toc buildToc(long opId) {
        final long started = System.nanoTime();
        final TeiDiv op = this.teiDivRepository.findById(opId)
                .orElseThrow(() -> new java.util.NoSuchElementException("no work " + opId));
        final Toc toc = Toc.fromRows(op, this.teiDivRepository.findDivRowsByTeiFileId(op.getTeiFile().getId()));
        // A cached TOC's divisions are used detached - isLeaf(), their DTOs,
        // their paragraphs - so their children are loaded now, as the old
        // per-division walk did, in batches of 100 (@BatchSize on dbChildren).
        for (TeiDiv div : toc) org.hibernate.Hibernate.initialize(div.getDbChildren());
        this.cacheToc.putAt(opId, toc);
        log.info("built the TOC of work {} ({} divisions) in {} ms", opId, toc.size(), (System.nanoTime() - started) / 1_000_000);
        return toc;
    }

    /** Whether a work's TOC is in the disk cache. */
    public boolean hasToc(long opId) {
        return this.cacheToc.has(opId);
    }

    /** The works whose TOC is not in the disk cache, at most `limit` of them, and how many works there are. */
    public record MissingTocs(List<Long> missing, int works) {}

    @Transactional(readOnly = true)
    public MissingTocs operaMissingToc(int limit) {
        final List<Long> opera = this.teiDivRepository.findOperaIds();
        final List<Long> missing = opera.stream().filter(id -> !this.cacheToc.has(id)).limit(limit).toList();
        return new MissingTocs(missing, opera.size());
    }

    /** Forgets a work's TOC on disk (its work was reimported or removed). */
    public void forgetToc(long opId) {
        this.cacheToc.remove(opId);
    }

    private final ConcurrentHashMap<Long, CompletableFuture<Toc>> tocBuilds = new ConcurrentHashMap<>();

    /**
     * A parsed node is a potentially very large DOM subtree: NodeCache keeps it
     * on disk, and in a memory tier bounded in bytes (a count bound - the old
     * 5,000-entry Caffeine cache - let crawlers fill the heap with whole works).
     *
     * XML parsing and DOM copying are also deliberately outside the caller's
     * database transaction.  A crawler can take seconds to parse a large TEI
     * file; holding a Hikari connection for that whole time starves unrelated
     * API requests.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Node getNode(TeiElem elem) {
        elem.setTeiRepo(this.teiRepo);
        final String key = NodeCache.key(elem);

        final Node cached = this.nodeCache.get(key);
        if (cached != null)
            return cached;

        // Avoid parsing/copying the same large division concurrently when a
        // cold cache is hit by several crawler or reader requests at once.
        final CompletableFuture<Node> mine = new CompletableFuture<>();
        final CompletableFuture<Node> inFlight = this.nodeBuilds.putIfAbsent(key, mine);
        if (inFlight != null) {
            try {
                inFlight.join();
            } catch (CompletionException failed) {
                // the same exception the building request got (a 404 stays a 404)
                if (failed.getCause() instanceof RuntimeException e) throw e;
                if (failed.getCause() instanceof Error e) throw e;
                throw failed;
            }
            final Node built = this.nodeCache.get(key);  // a tree of its own
            return built != null ? built : elem.getNode();
        }
        try {
            final Node raced = this.nodeCache.get(key);
            if (raced != null) {
                mine.complete(raced);
                return raced;
            }
            final Node resp = elem.getNode();
            this.nodeCache.put(key, resp);
            mine.complete(resp);
            return resp;
        } catch (RuntimeException | Error error) {
            mine.completeExceptionally(error);
            throw error;
        } finally {
            this.nodeBuilds.remove(key, mine);
        }
    }

    private final ConcurrentHashMap<String, CompletableFuture<Node>> nodeBuilds = new ConcurrentHashMap<>();

    /** Forgets a TEI file's parsed subtrees, on disk and in memory (it was reimported or removed). */
    public void forgetNodes(String teiFilename) {
        if (this.nodeCache != null) this.nodeCache.forgetFile(teiFilename);
    }

    /**
     * @param path of the form /author/opus/div1/div2 ...
     *
     * Caches the path's element ID, never the entity: a cached entity is
     * bound to the session of the request that loaded it (open-in-view
     * keeps that session for the whole request), and its lazy dbChildren
     * would then run SQL through another request's session and connection,
     * concurrently. In production that cancelled statements mid-flight and
     * returned connections to the pool inside an aborted transaction ("current
     * transaction is aborted" on unrelated later requests). Each call now gets
     * its own managed instance - by primary key, from the persistence context
     * when the request already loaded it.
     */
    @Transactional
    public TeiElem getByPath(String path) {
        final var fragms = Util.pathFragments(path);

        if (fragms.length < 2)
            RestUtil.throw400("path must be of the form '/author/opus/optional/remaining/subpath/and/subchapters");

        final var author = fragms[0];
        final var opus = fragms[1];

        final var rejoined = "/" + String.join("/", fragms);

        final Cache ids = this.cacheManager.getCache(CACHE_ELEM_ID_BY_PATH);
        final Long cachedId = ids == null ? null : ids.get(rejoined, Long.class);
        if (cachedId != null) {
            final TeiElem found = this.entityManager.find(TeiElem.class, cachedId);
            if (found != null)
                return this.withTeiRepo(found);
        }

        final var elem = this.retrieveElem(author, opus, rejoined);
        assert elem.getTeiFile() != null;
        // only persisted elements: path navigation can also end on an
        // in-memory leaf (a paragraph) that has no id to look up again
        if (ids != null && elem.getId() != null && this.entityManager.contains(elem))
            ids.put(rejoined, elem.getId());
        return this.withTeiRepo(elem);
    }

    /** nodeAsText/nodeAsXmlString and getOpus().getNode() need the content repository, up the parent chain. */
    private TeiElem withTeiRepo(TeiElem elem) {
        for (TeiElem e = elem; e != null; e = e.getParent())
            e.setTeiRepo(this.teiRepo);
        return elem;
    }

    /**
     * Optional lookup for stored collection paths, which may no longer exist.
     * Catch expected misses inside this transactional boundary: a miss escaping
     * getByPath's proxy would mark the collection read rollback-only even when
     * its DTO mapper catches it. Self-invocation keeps that exception here.
     */
    @Transactional(readOnly = true)
    public Optional<TeiDiv> findDivByPath(String path) {
        try {
            final TeiElem elem = this.getByPath(path);
            return elem instanceof TeiDiv div ? Optional.of(div) : Optional.empty();
        } catch (ResourceNotFoundException e) {
            return Optional.empty();
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().value() == 400 || e.getStatusCode().value() == 404)
                return Optional.empty();
            throw e;
        }
    }

    /**
     * The element at path with a copy of its node, or empty when the path
     * no longer resolves (removed book, deleted paragraph, missing TEI file).
     *
     * For callers inside a wider transaction that must survive a miss - the
     * vector search's hit resolution (PathContentResolver). getByPath's
     * not-found exception would mark that whole transaction rollback-only
     * once it crossed getByPath's own transactional proxy; here it is caught
     * on this side of every proxy (getByPath/getNode are self-invoked, so
     * their own @Cacheable/@Transactional do not apply).
     */
    @Transactional(readOnly = true)
    public Optional<ElemInfo> findElemInfoByPath(String path) {
        try {
            final TeiElem elem = this.getByPath(path);
            return Optional.of(ElemInfo.builder()
                    .teiElem(elem)
                    .nodeCopy(DomTool.deepCopy(this.getNode(elem)))
                    .build());
        } catch (RuntimeException e) {
            log.debug("{} does not resolve: {}", path, e.toString());
            return Optional.empty();
        }
    }

    /**
     * @param path i.e. /author/opus/rest/of/path
     *             contains the whole complete path, including the author, as first fragment,
     *             the opus name as second fragment, and, if any, the rest.
     * @return a couple contains first the Opus TeiDiv and the second, the actual TeiDiv corresponding to path
     */
    @Transactional
    protected TeiElem retrieveElem(String authorId, String opusId, String path) {

        assert authorId != null;
        assert opusId   != null;
        assert ! authorId.isBlank();
        assert ! opusId.isBlank();

        final TeiDiv opus = this.getOpus(authorId, opusId);

        TeiElem crt = opus;
        final var teiFile = opus.getTeiFile();
        assert teiFile != null;

        // 3. iterative : for each crt: div1,div2,div3 from /author/opusId/div1/div2/div3

        // endPart is path without author and opusid (the divs)
        final String pathEnd = this.pathProper(authorId, opusId, path);

        final String[] fragms = Util.pathFragments(pathEnd);
        for (String fragm: fragms) {
            final var ftype = FragmType.from(fragm);
            crt = ftype.getChildElem(crt);
            crt.setTeiFile(teiFile);

            if (crt.isDiv()  && !(crt instanceof TeiDiv)) {
                // if element is div but not gotten from the db, re-search it in the db so we can
                // get the full object with additional metadata (like TeiDiv dbChildren,
                // xpath and urlFragment computed at parsing))
                final Optional<TeiDiv> byTeiFileAndXpath = this.teiDivRepository.getByTeiFileAndXpath(teiFile, crt.getXpath());
                assert byTeiFileAndXpath.isPresent();
                crt = byTeiFileAndXpath.get();
            }

            crt.setTeiRepo(this.teiRepo);
        }

        assert crt.getTeiFile() != null;

        return crt;
    }

    /**
     * Resolves the 1-indexed nth element child of parent (see
     * TeiElem.elemChild), re-hydrating it from the DB if it turns out to be
     * a TeiDiv - the same rehydration retrieveElem does per path segment
     * above, needed because TeiElem.elemChild's div branch
     * (divElemChildForParent) doesn't attach teiFile/teiRepo on its own,
     * unlike its non-div branch: it expects the caller to swap in the real
     * persisted TeiDiv (with dbChildren, xpath, urlFragment) instead.
     * Used directly (rather than through a URL path fragment) by callers
     * that navigate by raw child index, e.g. FragmentResolutionService.
     */
    public TeiElem childElem(TeiElem parent, int nth) {
        final var teiFile = parent.getTeiFile();
        TeiElem child = TeiElem.elemChild(parent, nth);
        child.setTeiFile(teiFile);

        if (child.isDiv() && !(child instanceof TeiDiv)) {
            final Optional<TeiDiv> byTeiFileAndXpath = this.teiDivRepository.getByTeiFileAndXpath(teiFile, child.getXpath());
            assert byTeiFileAndXpath.isPresent();
            child = byTeiFileAndXpath.get();
        }

        child.setTeiRepo(this.teiRepo);
        return child;
    }


    /**
     * @return the end part of the path, without the author and opus name.
     */
    private String pathProper(String authorId, String opusId, String path) {

        final String expectedBeginning = String.format("/%s/%s", authorId, opusId);
        if (! path.startsWith(expectedBeginning))
            RestUtil.throw400(String.format("expected url to start with %s", expectedBeginning));

        String endPartOfUrl = path.substring(expectedBeginning.length());

        if (endPartOfUrl.contains(".")) {
            // remove extension if any
            endPartOfUrl = endPartOfUrl.split("\\.")[0];
        }
        if (endPartOfUrl.startsWith("/"))
            // remove beginning slash if any
            endPartOfUrl = endPartOfUrl.substring(1);

        return endPartOfUrl;
    }

    /**
     * an opus is a level-0 TeiDiv.
     */
    @Cacheable("opus")
    public TeiDiv getOpus(String authorId, String opusId) {
        final List<TeiDiv> opera = this.teiDivRepository.findOperaForAuthorStrId(authorId)
                .stream()
                .filter( teidiv -> teidiv.getUrlFragment().equals(opusId))
                .toList();

        if (opera.isEmpty())
            RestUtil.throw404(String.format("no opus for [%s/%s]", authorId, opusId));

        if (opera.size() > 1)
            RestUtil.throw500(String.format("several (%d) divs correspond to this url (%s), expected exactly 1", opera.size(), opusId));

        final TeiDiv op = opera.get(0);
        op.setTeiRepo(this.teiRepo);

        return op;
    }


    public byte[] getBinaryObject(String authorId, String opusId, String binaryObjectId) {

        final var binobjStrId = String.format("%s_%s_%s", authorId, opusId, binaryObjectId);

        if (! this.cacheBinaryObject.has(binobjStrId)) {
            final TeiDiv op = this.getOpus(authorId, opusId);
            final Node rootNode = this.getNode(op);
            final TeiDocument tei = new TeiDocument(rootNode);
            final byte[] bytes = tei.getBinaryObject(binaryObjectId);
            this.cacheBinaryObject.putAt(binobjStrId, bytes);
            return bytes;
        } else
            return (byte[]) this.cacheBinaryObject.getAt(binobjStrId);
    }

    // @Transactional here (not just on getToc()) because getToc() is called
    // via self-invocation (this.getToc(...)) from inside getParagraphs()'s
    // call chain below - Spring's proxy-based AOP doesn't intercept
    // self-invocations, so getToc()'s own @Transactional silently never
    // fires on that path, and its entityManager.merge() then blows up with
    // "No EntityManager with actual transaction available" on a cold cache
    // (it only "worked" before when getToc()'s manual DiskCache lookup
    // happened to already be warm from an earlier, properly-proxied call).
    // Annotating these actual external entry points establishes the
    // transaction up front, which the nested self-invoked getToc() then
    // just participates in (default REQUIRED propagation).
    @Transactional
    public List<TeiElem> getParagraphs(TeiDiv teiDiv) {
        return this.getParagraphs(teiDiv, true);
    }

    @Transactional
    public List<TeiElem> getParagraphs(TeiDiv teiDiv, long offset, int limit) {
        return this.getParagraphs(teiDiv, true, offset, limit);
    }

    /**
     *  get all 'paragraphs' of teiDiv, that is the first-level children of divs (can be
     *  paragraphs, lg, table etc)
     */
    public List<TeiElem> getParagraphs(TeiDiv teiDiv, boolean excludeLicense) {
        return this.getParagraphs(teiDiv, excludeLicense, 0, Integer.MAX_VALUE);
    }

    /**
     * Get a slice of the non-div children without materializing all preceding
     * and following paragraphs in a single list.
     */
    public List<TeiElem> getParagraphs(TeiDiv teiDiv, boolean excludeLicense, long offset, int limit) {
        if (offset < 0)
            throw new IllegalArgumentException("offset must not be negative");
        if (limit < 0)
            throw new IllegalArgumentException("limit must not be negative");
        if (limit == 0)
            return List.of();

        final var toc = this.getToc(teiDiv.getId());
        final var page = new ArrayList<TeiElem>(Math.min(limit, 1000));
        long remainingToSkip = offset;

        for (TeiDiv div: toc) {
            if (excludeLicense && div.isLicense())
                continue;

            div.setTeiRepo(this.teiRepo);
            final var allElems = div.getChildrenElements();
            for (TeiElem elem : allElems) {
                if (elem.isDiv())
                    continue;
                if (remainingToSkip > 0) {
                    remainingToSkip--;
                    continue;
                }
                if (page.size() == limit)
                    return page;
                page.add(elem);
            }
        }

        return page;
    }

    public TeiElem getById(Long divid) {
        final Optional<TeiDiv> opt = this.teiDivRepository.findById(Long.valueOf(divid));
        if (opt.isEmpty()) return null;

        final TeiDiv teiDiv = opt.get();
        teiDiv.setTeiRepo(this.teiRepo);
        return teiDiv;
    }
}


enum FragmType  { NTH, HEAD;

    public static final char NTH_INDICATOR = '_';

    public static FragmAndType from(String id) {
        if (id.charAt(0) == NTH_INDICATOR) {
            final var rest = id.substring(1, id.length());
            return new NthFragm(Integer.parseInt(rest));
        }
        return new DivHeadFragm(id);
    }
}
@Data @AllArgsConstructor
abstract class FragmAndType {
    String fragm;
    FragmType type;
    Integer nth;
    public abstract TeiElem getChildElem(TeiElem elem);
}
/*
    represents a URL fragment that uses an index (nth) to retrieve a child.

    usable for any TeiElem. the child identification is the number, starting at 1.
 */
class NthFragm extends FragmAndType {
    public NthFragm(int nth) { super(null, FragmType.NTH, nth);}

    @Override
    public TeiElem getChildElem(TeiElem parent) {
        return TeiElem.elemChild(parent, this.nth);
    }
}

/*
  usable for mysql-stored TeiDivs. the child identification is the urlFragment corresponding the div's head.
 */
class DivHeadFragm extends FragmAndType {
    public DivHeadFragm(String head) { super(head, FragmType.HEAD, null); }

    @Override
    public TeiElem getChildElem(TeiElem elem) {
        assert elem instanceof TeiDiv;
        return elem.getChildByUrlFragment(this.fragm);
    }
}
