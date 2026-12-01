// Licensed under the Apache License, Version 2.0 (the "License"); you may not
// use this file except in compliance with the License. You may obtain a copy of
// the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
// License for the specific language governing permissions and limitations under
// the License.

package com.cloudant.ziose.clouseau

import java.io.File
import java.io.FileNotFoundException
import java.io.EOFException
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

import org.apache.lucene.document.Document
import org.apache.lucene.index._
import org.apache.lucene.store._
import org.apache.lucene.search._
import grouping.SearchGroup
import grouping.{ TermGroupSelector, TopGroupsCollector, FirstPassGroupingCollector }
import org.apache.lucene.util.BytesRef
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.BooleanClause.Occur
import org.apache.lucene.queryparser.classic.ParseException
import org.apache.lucene.facet.FacetsConfig
import org.apache.lucene.facet.range.DoubleRange
import org.apache.lucene.search.highlight.{
  Highlighter,
  QueryScorer,
  SimpleHTMLFormatter,
  SimpleFragmenter
}
import org.apache.lucene.analysis.Analyzer
import _root_.com.cloudant.ziose.scalang
import scalang._
import collection.JavaConverters._

import Utils._

import scala.Some
import org.locationtech.spatial4j.context.SpatialContext
import org.locationtech.spatial4j.distance.DistanceUtils
import java.util.HashSet
import conversions._
import Utils.ensureElementsType
import java.lang.Throwable
import com.cloudant.ziose.core.ProcessContext
import com.cloudant.ziose.core.Codec
import com.cloudant.ziose.core.EngineWorker
import com.cloudant.ziose.core.Node
import zio.Cause
import zio.ZIO
import zio.&
import java.time.temporal.ChronoUnit
import java.time.Instant
import zio.Duration
import org.apache.lucene.facet.FacetsCollectorManager
import org.apache.lucene.facet.FacetsCollector
import org.apache.lucene.facet.DrillDownQuery
import org.apache.lucene.facet.range.DoubleRangeFacetCounts
import org.apache.lucene.facet.Facets
import scala.collection.mutable.ListBuffer
import org.apache.lucene.facet.sortedset.DefaultSortedSetDocValuesReaderState
import org.apache.lucene.facet.sortedset.SortedSetDocValuesFacetCounts
import scala.collection.mutable.{Set => MSet}

case class IndexServiceArgs(config: Configuration, name: String, queryParser: ClouseauQueryParser, writer: IndexWriter)
case class HighlightParameters(highlighter: Highlighter, highlightFields: List[String], highlightNumber: Int, analyzers: List[Analyzer])
case class CommitWaiter(tag: (Pid, Any), min_purge_seq: Long)

// These must match the records in dreyfus.
case class TopDocs(updateSeq: Long, totalHits: Long, hits: List[Hit])
case class Hit(order: List[Any], fields: List[Any])

case object InvalidReader extends Exception

case class FieldSchema(docValuesType: DocValuesType, pointDimensionCount: Int, indexOptions: IndexOptions)

class IndexService(ctx: ServiceContext[IndexServiceArgs])(implicit adapter: Adapter[_, _]) extends Service(ctx) with Instrumented {
  import IndexService._

  var lazyReader: Option[DirectoryReader] = None
  var updateSeq = getCommittedSeq
  var pendingSeq = updateSeq
  var purgeSeq = getCommittedPurgeSeq
  var pendingPurgeSeq = purgeSeq
  var committing = false
  var forceRefresh = false
  var idle = true
  var concurrentRequests = new AtomicInteger(0)
  var commitWaiters = List[CommitWaiter]()

  def reader = lazyReader.getOrElse(throw InvalidReader)
  def setReader(reader: DirectoryReader) =
    lazyReader = Some(reader)

  val searchTimer = metrics.timer("searches")
  val updateTimer = metrics.timer("updates")
  val deleteTimer = metrics.timer("deletes")
  val commitTimer = metrics.timer("commits")

  val parSearchTimeOutCount = metrics.counter("partition_search.timeout.count")

  // Start committer heartbeat
  val commitInterval = ctx.args.config.clouseau.commit_interval_secs
  val timeAllowed = ctx.args.config.clouseau.search_allowed_timeout_msecs
  val countFieldsEnabled = ctx.args.config.clouseau.count_fields

  val concurrentSearchEnabled = ctx.args.config.clouseau.concurrent_search_enabled
  val concurrentSearchLimit = ctx.args.config.clouseau.concurrent_search_limit
  // Check if the index is idle and optionally close it if there is no activity between
  //Two consecutive idle status checks.
  val closeIfIdleEnabled = ctx.args.config.clouseau.close_if_idle
  val idleTimeout = ctx.args.config.clouseau.idle_check_interval_secs
  val lruUpdateInterval = ctx.args.config.clouseau.lru_update_interval_msecs
  // Set initial default to be in the past so we don't miss first LRU update
  var lastLRUUpdate = Instant.now().minus(Duration.fromMillis(lruUpdateInterval * 2))
  // The index manager evicts the least recently used index when it is over capacity, but it only
  // learns about activity every lruUpdateInterval. Dreyfus holds this pid across the whole
  // await/search/update sequence of a request, so closing an index that served a call within that
  // interval fails requests that are still using it. Such an eviction waits until the index is quiet.
  // Activity is stamped when a call finishes, and searches still running on other fibers count as busy.
  @volatile var lastCallNanos = System.nanoTime()
  var lruClosePending = false

  val fieldSchemaCache = scala.collection.mutable.Map[String, FieldSchema]()

  override def handleInit(): Unit = {
    logger.debug(s"handleInit(capacity = ${adapter.capacity})")
    val reader = DirectoryReader.open(ctx.args.writer)
    readFieldSchema(reader)
    setReader(reader)
    sendEvery(self.pid, 'maybe_commit, commitInterval * 1000)
    send(self.pid, 'count_fields)
    adapter.setTag(ctx.args.name)

    if (closeIfIdleEnabled) {
      sendEvery(self.pid, 'close_if_idle, idleTimeout * 1000)
    }

    logger.debug(prefix_name("Opened at update_seq %d".format(updateSeq)))
  }

  private def readFieldSchema(reader: DirectoryReader) {
    for (fi <- FieldInfos.getMergedFieldInfos(reader).asScala) {
      fieldSchemaCache.put(fi.name, FieldSchema(fi.getDocValuesType(), fi.getPointDimensionCount(), fi.getIndexOptions))
    }
  }

  override def onTermination[PContext <: ProcessContext](reason: Codec.ETerm, ctx: PContext) = {
    ZIO.logTrace("onTermination") *> ZIO.succeedBlocking(exit(Codec.toScala(reason)))
  }

  override def handleCall(tag: (Pid, Any), msg: Any): Any = {
    idle = false
    val now = Instant.now
    val timeSinceLRUUpdateInMs = ChronoUnit.MILLIS.between(lastLRUUpdate, now)
    if (timeSinceLRUUpdateInMs > lruUpdateInterval) {
      lastLRUUpdate = now
      send('main, ('touch_lru, ctx.args.name))
    }
    try {
      internalHandleCall(tag, msg)
    } finally {
      lastCallNanos = System.nanoTime()
    }
  }

  // TODO the ClouseauTypeFactory should happen elsewhere
  def internalHandleCall(tag: (Pid, Any), msg: Any): Any = msg match {
    case request: SearchRequest =>
      if (concurrentSearchEnabled) {
        if (concurrentRequests.getAndIncrement() <= concurrentSearchLimit) {
          node.spawn(_ => {
                try {
                  val result = search(request)
                  Service.reply(tag, result)
                } finally {
                  lastCallNanos = System.nanoTime()
                  concurrentRequests.decrementAndGet()
                }
          })
          'noreply
        } else {
          // compensate for an increment we did in condition checking
          concurrentRequests.decrementAndGet()
          search(request)
        }
      } else {
        search(request)
      }
    case Group1Msg(query: String, field: String, refresh: Boolean, groupSort: Any, groupOffset: Int,
      groupLimit: Int) =>
      group1(query, field, refresh, groupSort, groupOffset, groupLimit)
    case request: Group2Msg =>
      group2(request)
    case 'get_update_seq =>
      ('ok, updateSeq)
    case 'get_purge_seq =>
      ('ok, purgeSeq)
    case UpdateDocMsg(id: String, doc: Document) =>
      val schemaFailures = updateAndVerifyFieldSchema(doc)
      if (schemaFailures.isEmpty) {
        logger.debug(prefix_name("Updating %s".format(id)))
        updateTimer.time {
          ctx.args.writer.updateDocument(new Term("_id", id), doc)
        }
        'ok
      } else {
        ('error, ('bad_request, "Inconsistent data types used for the following fields: %s".format(schemaFailures.mkString(","))))
      }
    case DeleteDocMsg(id: String) =>
      logger.debug(prefix_name("Deleting %s".format(id)))
      deleteTimer.time {
        ctx.args.writer.deleteDocuments(new Term("_id", id))
      }
      'ok
    case CommitMsg(commitSeq: Long) => // deprecated
      pendingSeq = commitSeq
      logger.debug(prefix_name("Pending sequence is now %d".format(commitSeq)))
      'ok
    case SetUpdateSeqMsg(newSeq: Long) =>
      pendingSeq = newSeq
      logger.debug(prefix_name("Pending sequence is now %d".format(newSeq)))
      'ok
    case SetPurgeSeqMsg(newPurgeSeq: Long) =>
      if (newPurgeSeq <= purgeSeq) {
        return 'ok
      }
      pendingPurgeSeq = newPurgeSeq
      logger.debug(prefix_name("purge sequence is now %d".format(newPurgeSeq)))
      commitWaiters = CommitWaiter(tag, newPurgeSeq) :: commitWaiters
      self ! 'maybe_commit
      'noreply
    case 'info =>
      ('ok, getInfo)
    case ('create_snapshot, snapshotDir: String) =>
      createSnapshot(snapshotDir)
  }

  override def handleCast(msg: Any) = msg match {
    case ('merge, maxNumSegments: Int) =>
      logger.debug(prefix_name("Forcibly merging index to no more than %d segments.".format(maxNumSegments)))
      node.spawn(_ => {
        ctx.args.writer.forceMerge(maxNumSegments, true)
        ctx.args.writer.commit
        forceRefresh = true
        logger.debug(prefix_name("Forced merge complete."))
      })
      ()
    case _ =>
      'ignored
  }

  override def handleInfo(msg: Any) = msg match {
    case 'close =>
      exit(msg)
    case ('close, 'lru) =>
      closeForLRU()
    case 'lru_close_retry =>
      lruClosePending = false
      closeForLRU()
    case ('close, reason) =>
      exit(reason)
    case ('close_if_idle) =>
      if (idle && !ctx.args.writer.hasPendingMerges()) {
        exit("Idle Timeout")
      }
      idle = true
    case 'count_fields =>
      countFields
    case 'delete =>
      val dir = ctx.args.writer.getDirectory
      ctx.args.writer.close()
      for (name <- dir.listAll) {
        dir.deleteFile(name)
      }
      exit('deleted)
    case 'maybe_commit =>
      commit(pendingSeq, pendingPurgeSeq)
    case ('committed, newUpdateSeq: Number, newPurgeSeq: Number) =>
      updateSeq = newUpdateSeq.longValue
      purgeSeq = newPurgeSeq.longValue
      forceRefresh = true
      committing = false
      logger.debug(prefix_name("Committed update sequence %d and purge sequence %d".format(newUpdateSeq, newPurgeSeq)))
      val(completed, waiting) = commitWaiters.partition(w => w.min_purge_seq <= purgeSeq)
      completed.foreach(w => Service.reply(w.tag, 'ok))
      commitWaiters = waiting
      self ! 'maybe_commit
    case ('commit_failed, failedUpdateSeq: Number, failedPurgeSeq: Number) =>
      committing = false
      commitWaiters.foreach(w => Service.reply(w.tag, ('error, 'commit_failed)))
      exit('commit_failed)
  }

  private def closeForLRU(): Unit = {
    val quietMs = if (concurrentRequests.get() > 0) 0L else (System.nanoTime() - lastCallNanos) / 1000000
    if (quietMs >= lruUpdateInterval) {
      exit('lru)
    } else if (!lruClosePending) {
      lruClosePending = true
      sendAfter(self.pid, 'lru_close_retry, lruUpdateInterval - quietMs)
    }
  }

  def countFields() = {
    if (countFieldsEnabled) {
      val leaves = reader.leaves().iterator()
      val warningThreshold = ctx.args.config.clouseau.field_count_warn_threshold
      val fields = new HashSet[String]()
      while (leaves.hasNext() && fields.size <= warningThreshold) {
        val fieldInfoIter = leaves.next.reader().getFieldInfos().iterator()
        while (fieldInfoIter.hasNext() && fields.size <= warningThreshold) {
          fields.add(fieldInfoIter.next().name)
        }
      }
      if (fields.size > warningThreshold) {
        logger.warn(prefix_name(
          "Index has more than %d fields, ".format(warningThreshold) +
            "too many fields will lead to heap exhaustion"))
      }
    }
    ()
  }

  override def exit(msg: Any) = {
    logger.debug(prefix_name("Closed with reason: %.1000s".format(msg)))
    try {
      reader.close()
    } catch {
      case e: IOException => logger.warn(prefix_name("Error while closing reader"), e)
    }
    try {
      ctx.args.writer.rollback()
    } catch {
      case e: AlreadyClosedException => 'ignored
      case e: IOException =>
        logger.warn(prefix_name("Error while closing writer"), e)
    } finally {
      super.exit(msg)
    }
    ()
  }

  private def commit(newUpdateSeq: Long, newPurgeSeq: Long) {
    if (!committing && (newUpdateSeq > updateSeq || newPurgeSeq > purgeSeq)) {
      committing = true
      val index = self
      node.spawn(_ => {
        var commitData = Map.apply(
          "update_seq" -> newUpdateSeq.toString,
          "purge_seq" -> newPurgeSeq.toString)
        ctx.args.writer.setLiveCommitData(commitData.asJava.entrySet)
        try {
          commitTimer.time {
            ctx.args.writer.commit()
          }
          index ! ('committed, newUpdateSeq, newPurgeSeq)
        } catch {
          case e: AlreadyClosedException =>
            logger.error(prefix_name("Commit failed to closed writer"), e)
            index ! ('commit_failed, newUpdateSeq, newPurgeSeq)
          case e: IOException =>
            logger.error(prefix_name("Failed to commit changes"), e)
            index ! ('commit_failed, newUpdateSeq, newPurgeSeq)
        }
      })
    }
  }

  private def updateAndVerifyFieldSchema(doc: Document): MSet[String] = {
    val result = MSet.empty[String]
    val newFields = scala.collection.mutable.Map[String, FieldSchema]()

    for (field <- doc.iterator().asScala) {
      val fieldName = field.name()
      val newIndexOptions = field.fieldType.indexOptions()
      val newDocValuesType = field.fieldType.docValuesType()
      val newPointDimensionCount = field.fieldType.pointDimensionCount()
      if (newIndexOptions != IndexOptions.NONE || newDocValuesType != DocValuesType.NONE || newPointDimensionCount > 0) {
        newFields.get(fieldName).orElse(fieldSchemaCache.get(fieldName)) match {
          case Some(existing) =>
            var mismatch = false
            if (newIndexOptions != IndexOptions.NONE &&
              existing.indexOptions != IndexOptions.NONE &&
              newIndexOptions != existing.indexOptions) {
              mismatch = true
            }
            if (newDocValuesType != DocValuesType.NONE &&
             existing.docValuesType != DocValuesType.NONE &&
             newDocValuesType != existing.docValuesType) {
              mismatch = true
            }
            if (newPointDimensionCount > 0 && existing.pointDimensionCount > 0 &&
              newPointDimensionCount != existing.pointDimensionCount) {
              mismatch = true;
            }
            if (mismatch) {
              result += field.name()
            } else if (!mismatch) {
              val mergedDv = if (existing.docValuesType != DocValuesType.NONE) existing.docValuesType else newDocValuesType
              val mergedDim = if (existing.pointDimensionCount > 0) existing.pointDimensionCount else newPointDimensionCount
              val mergedOpts = if (existing.indexOptions != IndexOptions.NONE) existing.indexOptions else newIndexOptions
              newFields.put(fieldName, FieldSchema(mergedDv, mergedDim, mergedOpts))
            }
          case None =>
            newFields.put(fieldName, FieldSchema(newDocValuesType, newPointDimensionCount, newIndexOptions))
        }
      }
    }
    if (result.isEmpty) {
      fieldSchemaCache ++= newFields
    }
    result
  }

  private def search(request: SearchRequest): Any = {
    val queryString = request.options.getOrElse('query, "*:*").asInstanceOf[String]
    val refresh = request.options.getOrElse('refresh, true).asInstanceOf[Boolean]
    val limit = request.options.getOrElse('limit, 25).asInstanceOf[Int]

    val partition: Option[String] = getOption[String](request.options, 'partition)

    val counts: Option[List[String]] = getListOfStringsOption(request.options, 'counts)

    val ranges = getRanges(request.options)

    val includeFields: Option[Set[String]] = getIncludeFields(request.options)

    val legacy = request.options.getOrElse('legacy, false).asInstanceOf[Boolean]

    parseQuery(queryString, partition) match {
      case baseQuery: Query =>
        safeSearch {
          val query = getDrilldown(request.options) match {
            case Some(categories: List[_]) => {
              val drilldownQuery = new DrillDownQuery(
                ClouseauTypeFactory.facetsConfig, baseQuery)
              for (category <- categories) {
                val category1 = category.toArray
                val len = category1.length
                try {
                  if (len < 3) {
                    drilldownQuery.add(category1(0), category1.drop(1): _*)
                  } else { // if there are multiple values OR them.
                    val dim = category1(0)
                    for (label <- category1.drop(1)) {
                      drilldownQuery.add(dim, label)
                    }
                  }
                } catch {
                  case e: IllegalArgumentException =>
                    throw new ParseException(e.getMessage)
                  case e: ArrayStoreException =>
                    throw new ParseException(category +
                      " contains a non-string item")
                }
              }
              drilldownQuery
            }
            case Some(_) =>
              throw new ParseException("invalid drilldown query")
            case None => baseQuery
          }
          val searcher = getSearcher(refresh)

          val sort = parseSort(request.options.getOrElse('sort, 'relevance)).rewrite(searcher)
          val after = toScoreDoc(sort, getOption(request.options, 'after))

          val hitsCollectorManager = (limit, after, sort) match {
            case (0, _, _) =>
              // TODO optimize to searcher.count(query) sometime
              new TotalHitCountCollectorManager(searcher.getSlices())
            case (_, None, Sort.RELEVANCE) =>
              new TopScoreDocCollectorManager(limit, Int.MaxValue)
            case (_, Some(scoreDoc), Sort.RELEVANCE) =>
              // TODO consider reducing accuracy of hit count for performance
              // by removing Int.MaxValue here and below.
              new TopScoreDocCollectorManager(limit, scoreDoc, Int.MaxValue)
            case (_, None, sort1: Sort) =>
              new TopFieldCollectorManager(sort1, limit, Int.MaxValue)
            case (_, Some(fieldDoc: FieldDoc), sort1: Sort) =>
              new TopFieldCollectorManager(sort1, limit, fieldDoc, Int.MaxValue)
            case (_, Some(_), _) =>
              throw new ParseException("invalid 'after' query")
          }

          val collectorManager = if (counts.isDefined || ranges.isDefined) {
            new MultiCollectorManager(hitsCollectorManager, new FacetsCollectorManager())
          } else {
            new MultiCollectorManager(hitsCollectorManager)
          }

          if (partition.isDefined) {
            searcher.setTimeout(queryTimeout)
          }

          val reduces = searchTimer.time {
              searcher.search(query, collectorManager)
          }

          if (searcher.timedOut) {
            throw new ParseException("Query exceeded allowed time: " + timeAllowed + "ms.")
          }

          if (logger.isDebugEnabled()) {
            // getTotalHits is expensive.
            logger.debug(prefix_name(
              "search for '%s' limit=%d, refresh=%s had %d hits"
                .format(query, limit, refresh, getTotalHits(reduces(0)))))
          }
          val HPs = getHighlightParameters(request.options, query)

          val hits = getHits(reduces(0), searcher, includeFields, HPs)
          val facets: List[_] = if (reduces.length == 2) {
            convertFacets(searcher, counts, ranges, reduces(1).asInstanceOf[FacetsCollector])
          } else {
            Nil
          }

          if (legacy) {
            ('ok, TopDocs(updateSeq, getTotalHits(reduces(0)), hits))
          } else {
            ('ok, List(
              ('update_seq, updateSeq),
              ('total_hits, getTotalHits(reduces(0))),
              ('hits, hits)
            ) ++ facets)
          }
        }
      case error =>
        error
    }
  }

  private def queryTimeout = {
    new QueryTimeoutImpl(timeAllowed) {
      override def shouldExit(): Boolean = {
        val result = super.shouldExit()
        if (result) {
          parSearchTimeOutCount += 1
        }
        result
      }
    }
  }

  private def getTotalHits(reduce: Any) = reduce match {
    case totalHits: Int =>
      totalHits
    case topDocs: org.apache.lucene.search.TopDocs =>
      topDocs.totalHits.value
  }

  private def getHits(reduce: Any, searcher: IndexSearcher,
                      includeFields: Option[Set[String]], HPs: Option[HighlightParameters] = None) =
    reduce match {
      case topDocs: org.apache.lucene.search.TopDocs =>
        val storedFields = searcher.storedFields
        topDocs.scoreDocs.map({ docToHit(storedFields, _, includeFields, HPs) }).toList
      case _: Int =>
        Nil
    }

  private def group1(queryString: String, field: String, refresh: Boolean, groupSort: Any,
                     groupOffset: Int, groupLimit: Int): Any = parseQuery(queryString, None) match {
    case query: Query =>
      val searcher = getSearcher(refresh)
      safeSearch {
        val fieldName = validateGroupField(field)
        val selector = new TermGroupSelector(fieldName)
        val collector = new FirstPassGroupingCollector(selector,
          parseSort(groupSort).rewrite(searcher), groupLimit)
        searchTimer.time {
          searcher.search(query, collector)
          collector.getTopGroups(groupOffset) match {
            case null =>
              ('ok, List())
            case topGroups =>
              ('ok, topGroups.asScala map {
                g => (g.groupValue, convertOrder(g.sortValues))
              })
          }
        }
      }
    case error =>
      error
  }

  private def group2(request: Group2Msg): Any = {
    val queryString = request.options.getOrElse('query, "*:*").asInstanceOf[String]
    val field = request.options('field).asInstanceOf[String]
    val refresh = request.options.getOrElse('refresh, true).asInstanceOf[Boolean]
    val groups = getGroups(request.options).getOrElse(List())
    val groupSort = request.options('group_sort)
    val docSort = request.options('sort)
    val docLimit = request.options.getOrElse('limit, 25).asInstanceOf[Int]
    val includeFields: Option[Set[String]] = getIncludeFields(request.options)
    parseQuery(queryString, None) match {
      case query: Query =>
        val searcher = getSearcher(refresh)
        val groups1 = groups.map {
          g => makeSearchGroup(g)
        }
        safeSearch {
          val fieldName = validateGroupField(field)
          val selector = new TermGroupSelector(fieldName)
          val collector = new TopGroupsCollector(selector, groups1.asJava,
            parseSort(groupSort).rewrite(searcher),
            parseSort(docSort).rewrite(searcher), docLimit, false)
          searchTimer.time {
            searcher.search(query, collector)
            collector.getTopGroups(0) match {
              case null =>
                ('ok, 0, 0, List())
              case topGroups => {
                val HPs = getHighlightParameters(request.options, query)
                val storedFields = searcher.storedFields
                ('ok, topGroups.totalHitCount, topGroups.totalGroupedHitCount,
                  topGroups.groups.map {
                    g =>
                      (
                        g.groupValue,
                        g.totalHits.value,
                        g.scoreDocs.map({
                          docToHit(storedFields, _, includeFields, HPs)
                        }).toList
                      )
                  }.toList)
              }
            }
          }
        }
      case error =>
        error
    }
  }

  private def getHighlightParameters(options: Map[Symbol, Any], query: Query): Option[HighlightParameters] =
    getListOfStringsOption(options, 'highlight_fields).map(highlightFields => {
      val preTag = options.getOrElse('highlight_pre_tag,
        "<em>").asInstanceOf[String]
      val postTag = options.getOrElse('highlight_post_tag,
        "</em>").asInstanceOf[String]
      val highlightNumber = options.getOrElse('highlight_number,
        1).asInstanceOf[Int] //number of fragments
      val highlightSize = options.getOrElse('highlight_size, 0).
        asInstanceOf[Int]
      val htmlFormatter = new SimpleHTMLFormatter(preTag, postTag)
      val highlighter = new Highlighter(htmlFormatter, new QueryScorer(query))
      if (highlightSize > 0) {
        highlighter.setTextFragmenter(new SimpleFragmenter(highlightSize))
      }
      val analyzers = highlightFields.map { field =>
        ctx.args.queryParser.getAnalyzer() match {
          case a1: PerFieldAnalyzer =>
            a1.getWrappedAnalyzer(field)
          case a2: Analyzer =>
            a2
        }
      }
      HighlightParameters(highlighter, highlightFields, highlightNumber, analyzers)
    })

  private def validateGroupField(field: String) = {
    IndexService.SORT_FIELD_RE.findFirstMatchIn(field) match {
      case Some(IndexService.SORT_FIELD_RE(_fieldOrder, fieldName, "string")) =>
        (fieldName)
      case Some(IndexService.SORT_FIELD_RE(_fieldOrder, fieldName, null)) =>
        (fieldName)
      case Some(IndexService.SORT_FIELD_RE(_fieldOrder, fieldName, "number")) =>
        throw new ParseException("Group by number not supported. Group by string terms only.")
      case Some(other) =>
        throw new ParseException("Unrecognized group_field value: " + other)
      case None =>
        throw new ParseException("Unrecognized group_field parameter: "
          + field)
    }
  }

  private def makeSearchGroup(group: Any): SearchGroup[BytesRef] = group match {
    case (None, order: List[AnyRef @unchecked]) =>
      val result: SearchGroup[BytesRef] = new SearchGroup
      result.sortValues = order.collect({ case ref: AnyRef => ref }).toArray
      result
    case (Some(name: String), order: List[AnyRef @unchecked]) =>
      val result: SearchGroup[BytesRef] = new SearchGroup
      result.groupValue = name
      result.sortValues = order.collect({ case ref: AnyRef => ref }).toArray
      result
  }

  private def parseQuery(query: String, partition: Option[String]): Any = {
    safeSearch {
      partition match {
        case None =>
          ctx.args.queryParser.parse(query)
        case Some(p) =>
          val builder = new BooleanQuery.Builder()
            .add(new TermQuery(new Term("_partition", p)), Occur.MUST)
            .add(ctx.args.queryParser.parse(query), Occur.MUST)
          builder.build
      }
    }
  }

  private def safeSearch[A](fun: => A): Any = try {
    fun
  } catch {
    case e: NumberFormatException =>
      ('error, ('bad_request, "cannot sort string field as numeric field"))
    case e: ClassCastException =>
      ('error, ('bad_request, "Malformed query syntax"))
    case e: ParseException =>
      ('error, ('bad_request, e.getMessage))
    case e: RuntimeException =>
      var cause = e.getCause
      if (cause.isInstanceOf[FileNotFoundException] || cause.isInstanceOf[EOFException]) {
        exit('index_corrupted)
      }
      ('error, e.getMessage)
    case e: Throwable =>
      ('error, e.getMessage)
  }

  private def getSearcher(refresh: Boolean): IndexSearcher = {
    if (forceRefresh || refresh) {
      reopenIfChanged()
    }
    new IndexSearcher(reader)
  }

  private def reopenIfChanged() = {
    val newReader = DirectoryReader.openIfChanged(reader)
    if (newReader != null) {
      reader.close()
      setReader(newReader)
      forceRefresh = false
    }
  }

  private def getInfo: List[Any] = {
    reopenIfChanged()
    List(
      ('disk_size, getDiskSize),
      ('doc_count, reader.numDocs),
      ('doc_del_count, reader.numDeletedDocs),
      ('pending_seq, pendingSeq),
      ('committed_seq, getCommittedSeq),
      ('purge_seq, purgeSeq)
    )
  }

  private def getDiskSize = {
    val sizes = reader.directory.listAll map {
      reader.directory.fileLength
    }
    sizes.sum
  }

  private def getCommittedSeq: Long = {
    getSeq("update_seq")
  }

  private def getCommittedPurgeSeq: Long = {
    getSeq("purge_seq")
  }

  private def getSeq(key: String): Long = {
    val it = ctx.args.writer.getLiveCommitData.iterator
    while (it.hasNext) {
      val e = it.next
      if (e.getKey.equals(key)) {
        return e.getValue.toLong
      }
    }
    0L
  }

  private def parseSort(v: Any): Sort = v match {
    case 'relevance =>
      Sort.RELEVANCE
    case field: String =>
      new Sort(toSortField(field))
    case fields: List[String @unchecked] =>
      new Sort(fields.map(toSortField).toArray: _*)
  }

  private def docToHit(storedFields: StoredFields, scoreDoc: ScoreDoc,
                       includeFields: Option[Set[String]] = null, HPs: Option[HighlightParameters] = None): Hit = {
    val doc = includeFields match {
      case None =>
        storedFields.document(scoreDoc.doc)
      case Some(fields) =>
        storedFields.document(scoreDoc.doc, fields.asJava)
    }

    var fields = doc.getFields.asScala.foldLeft(Map[String, Any]())((acc, field) => {
      val value = field.numericValue match {
        case null =>
          field.stringValue
        case num =>
          num
      }
      acc.get(field.name) match {
        case None =>
          acc + (field.name -> value)
        case Some(list: List[_]) =>
          acc + (field.name -> (value :: list))
        case Some(existingValue: Any) =>
          acc + (field.name -> List(value, existingValue))
      }
    })
    val order = scoreDoc match {
      case fieldDoc: FieldDoc =>
        convertOrder(fieldDoc.fields) :+ scoreDoc.doc
      case _ =>
        List[Any](scoreDoc.score, scoreDoc.doc)
    }

    HPs match {
      case Some(parameters: HighlightParameters) => {
        val highlights = (parameters.highlightFields zip parameters.analyzers).map {
          case (field, analyzer) =>
            (field, doc.getValues(field).flatMap { v =>
              parameters.highlighter.getBestFragments(analyzer, field,
                v, parameters.highlightNumber).toList
            }.toList)
        }
        fields += "_highlights" -> highlights.toList
      }
      case None => ()
    }
    Hit(order, fields.toList)
  }

  private def convertOrder(order: Array[AnyRef]): List[Any] = {
    order.map {
      case (null) =>
        'null
      case (v) =>
        v
    }.toList
  }

  private def toSortField(field: String): SortField = field match {
    case "<score>" =>
      IndexService.INVERSE_FIELD_SCORE
    case "-<score>" =>
      SortField.FIELD_SCORE
    case "<doc>" =>
      SortField.FIELD_DOC
    case "-<doc>" =>
      IndexService.INVERSE_FIELD_DOC
    case IndexService.DISTANCE_RE(fieldOrder, fieldLon, fieldLat, lon, lat, units) =>
      val radius = units match {
        case "mi" => DistanceUtils.EARTH_EQUATORIAL_RADIUS_MI
        case "km" => DistanceUtils.EARTH_EQUATORIAL_RADIUS_KM
        case null => DistanceUtils.EARTH_EQUATORIAL_RADIUS_KM
      }
      val ctx = SpatialContext.GEO
      val point = ctx.makePoint(lon.toDouble, lat.toDouble)
      val degToKm = DistanceUtils.degrees2Dist(1, radius)
      val valueSource = new DistanceValueSource(ctx, fieldLon, fieldLat, degToKm, point)
      valueSource.getSortField(fieldOrder == "-")
    case IndexService.SORT_FIELD_RE(fieldOrder, fieldName, fieldType) =>
      new SortField(fieldName,
        fieldType match {
          case "string" =>
            SortField.Type.STRING
          case "number" =>
            SortField.Type.DOUBLE
          case null =>
            SortField.Type.DOUBLE
          case _ =>
            throw new ParseException("Unrecognized type: " + fieldType)
        }, fieldOrder == "-")
    case _ =>
      throw new ParseException("Unrecognized sort parameter: " + field)
  }

  private def convertFacets(
    searcher: IndexSearcher,
    counts: Option[List[String]],
    ranges: Option[List[Product2[RangesName, List[Product2[RangesLabel, RangesQuery]]]]],
     fc: FacetsCollector) = {
      (counts match {
        case None => Nil
        case Some(counts) =>
          List(('counts, convertCounts(searcher, counts, fc)))
      }) ++
      (ranges match {
        case None => Nil
        case Some(ranges) =>
          List(('ranges, convertRanges(searcher, ranges, fc)))
      })
  }

  private def convertCounts(searcher: IndexSearcher, counts: List[String], fc: FacetsCollector) = {
    val reader = searcher.getIndexReader
    reader.getDocCount(FacetsConfig.DEFAULT_INDEX_FIELD_NAME) match {
      case 0 => Nil
      case _ =>
        // TODO state should be created once and re-used for a given IndexReader.
        val state = new DefaultSortedSetDocValuesReaderState(reader, ClouseauTypeFactory.facetsConfig)
        val facets = new SortedSetDocValuesFacetCounts(state, fc)
        counts.map { count =>
          collectFacets(count, facets)
        }
    }
  }

  private def convertRanges(
    searcher: IndexSearcher,
    ranges: List[Product2[RangesName, List[Product2[RangesLabel, RangesQuery]]]],
    fc: FacetsCollector) = {
      ranges.map { range =>
        val facets = toDoubleRangeFacetCounts(fc, range._1, range._2)
        collectFacets(range._1, facets)
      }
  }

  private def toDoubleRangeFacetCounts(fc: FacetsCollector, field: RangesLabel, rangeQueries: List[Product2[RangesLabel, RangesQuery]]) = {
    val ranges = new ListBuffer[DoubleRange]
    for (rangeQuery <- rangeQueries) {
      ctx.args.queryParser.parseDoubleRange(rangeQuery._1, rangeQuery._2) match {
        case Some(doubleRange) => ranges += doubleRange
        case None => ()
      }
    }
    new DoubleRangeFacetCounts(field, fc, ranges.toArray: _*)
  }

  private def collectFacets(dim: String, facets: Facets) = {
    facets.getAllChildren(dim) match {
      case null => (List(dim), 0.0, Nil)
      case facetResult => (List(dim), facetResult.value,
        facetResult.labelValues.map(lv => (List(dim, lv.label), lv.value, Nil)).toList)
    }
  }

  private def toScoreDoc(sort: Sort, after: Option[Any]): Option[ScoreDoc] = after match {
    case None =>
      None
    case Some((score: Any, doc: Any)) =>
      Some(new ScoreDoc(ClouseauTypeFactory.toInteger(doc),
        ClouseauTypeFactory.toFloat(score)))
    case Some(list: List[Object @unchecked]) =>
      val doc = list.last
      sort.getSort match {
        case Array(SortField.FIELD_SCORE) =>
          Some(new ScoreDoc(ClouseauTypeFactory.toInteger(doc),
            ClouseauTypeFactory.toFloat(list.head)))
        case _ =>
          val fields = list dropRight 1
          val sortfields = sort.getSort.toList
          if (fields.length != sortfields.length) {
            throw new ParseException("sort order not compatible with given bookmark")
          }
          Some(new FieldDoc(ClouseauTypeFactory.toInteger(doc),
            Float.NaN, sortfields.zip(fields).map {
              case (_, 'null) =>
                null
              case (_, str: String) =>
                Utils.stringToBytesRef(str)
              case (SortField.FIELD_SCORE, number: java.lang.Double) =>
                java.lang.Float.valueOf(number.floatValue())
              case (IndexService.INVERSE_FIELD_SCORE, number: java.lang.Double) =>
                java.lang.Float.valueOf(number.floatValue())
              case (SortField.FIELD_DOC, number: java.lang.Double) =>
                java.lang.Integer.valueOf(number.intValue())
              case (IndexService.INVERSE_FIELD_DOC, number: java.lang.Double) =>
                java.lang.Integer.valueOf(number.intValue())
              case (_, field) =>
                field
            }.toArray))
      }
      case Some(_) =>
        throw new ParseException("invalid format for 'after' option")
  }

  private def createSnapshot(snapshotDir: String) = {
    try {
      getSnapshotDeletionPolicy().snapshot(new File(snapshotDir))
      'ok
    } catch {
      case e: IllegalStateException =>
        ('error, e.getMessage)
      case e: IOException =>
        ('error, e.getMessage)
    }
  }

  private def getSnapshotDeletionPolicy(): ExternalSnapshotDeletionPolicy = {
    ctx.args.writer.getConfig().getIndexDeletionPolicy().asInstanceOf[ExternalSnapshotDeletionPolicy]
  }

  private def prefix_name(str: String): String = {
    ctx.args.name + " " + str
  }

  override def toString: String = {
    ctx.args.name
  }
}

object IndexService {
  val logger = LoggerFactory.getLogger("clouseau")
  val INVERSE_FIELD_SCORE = new SortField(null, SortField.Type.SCORE, true)
  val INVERSE_FIELD_DOC = new SortField(null, SortField.Type.DOC, true)
  val SORT_FIELD_RE = """^([-+])?([\.\w]+)(?:<(\w+)>)?$""".r
  val FP = """([-+]?[0-9]+(?:\.[0-9]+)?)"""
  val DISTANCE_RE = "^([-+])?<distance,([\\.\\w]+),([\\.\\w]+),%s,%s,(mi|km)>$".format(FP, FP).r

  private def buildArgs(config: Configuration, path: String, options: AnalyzerOptions)(implicit
    adapter: Adapter[_, _]
  ): Either[Any, IndexServiceArgs] = {
    val rootDir = new File(config.clouseau.dir)
    val dir = newDirectory(config.clouseau, new File(rootDir, path))
    try {
      initArgs(config, path, options, dir)
    } catch {
      case e: IllegalArgumentException => Left(('error, Option(e.getMessage).getOrElse(e.toString)))
      case _: FileNotFoundException | _: EOFException => {
        logger.error(s"Index ${path} is corrupted and will be rebuilt")
        for (file <- dir.listAll) {
          dir.deleteFile(file)
        }
        initArgs(config, path, options, dir)
      }
      case e: IOException => {
        Left(('error, Option(e.getMessage).getOrElse(e.toString)))
      }
    }
  }

  private def initArgs(config: Configuration, path: String, options: AnalyzerOptions, dir: FSDirectory): Either[Any, IndexServiceArgs] = {
    SupportedAnalyzers.createAnalyzer(options) match {
      case Some(analyzer) =>
        val queryParser = new ClouseauQueryParser("default", analyzer)
        val writerConfig = new IndexWriterConfig(analyzer)
        writerConfig.setUseCompoundFile(false)
        writerConfig.setIndexDeletionPolicy(new ExternalSnapshotDeletionPolicy(dir))
        val writer = new IndexWriter(dir, writerConfig)
        Right(IndexServiceArgs(config, path, queryParser, writer))
      case None =>
        Left(('error, 'no_such_analyzer))
    }
  }

  def openZIO(
    node: ClouseauNode,
    config: Configuration,
    path: String,
    options: AnalyzerOptions
  )(implicit adapter: Adapter[_, _]): ZIO[Node & EngineWorker, Nothing, Any] = {
    val spawnOrError: ZIO[Node & EngineWorker, Throwable, Any] =
      ZIO.uninterruptibleMask { restore =>
        for {
          built <- ZIO.attemptBlocking(buildArgs(config, path, options))
          result <- built match {
            case Right(serviceArgs) =>
              val serviceCtx = new ServiceContext[IndexServiceArgs] { val args = serviceArgs }
              val spawned = node
                .spawnServiceZIO[IndexService, IndexServiceArgs](IndexServiceBuilder.make(node, serviceCtx))
                .map(actor => ('ok, Pid.toScala(actor.self.pid)))
              restore(spawned)
                .catchAll { error =>
                  ZIO.attempt(serviceArgs.writer.rollback()).ignore.as(('error, error.toString))
                }
                .onInterrupt(ZIO.attempt(serviceArgs.writer.rollback()).ignore)
            case Left(errorTerm) =>
              ZIO.succeed(errorTerm)
          }
        } yield result
      }
    spawnOrError.catchAllCause { cause =>
      if (cause.isInterrupted) ZIO.failCause(cause.stripFailures)
      else ZIO.succeed(('error, causeMessage(cause)))
    }
  }

  private def causeMessage(cause: Cause[Throwable]): String = {
    val t = cause.squash
    Option(t.getMessage).getOrElse(t.toString)
  }

  private def newDirectory(config: ClouseauConfiguration, path: File): FSDirectory = {
    val dirClassName = config.dir_class
    val dirClass = Class.forName(dirClassName)
    val dirCtor = dirClass.getConstructor(classOf[Path])
    dirCtor.newInstance(path.toPath()).asInstanceOf[FSDirectory]
  }

  /**
   * Returns the Option[List[List[String]]] of a `drilldown` key from given map of options if it is in correct format.
   *
   * @param options: Map[Symbol, Any] - map of options to extract `drilldown` key
   * @return An optional value of a `drilldown` key as `Option[List[List[String]]]`
   * @throws ParseException
   *
   */

  private[clouseau] def getDrilldown(options: Map[Symbol, Any]): Option[List[List[String]]] = {
    val asListOfStrings: PartialFunction[Any, List[String]] = ensureElementsType(
      { case string: String => string },
      { case (container, element) => throw new ParseException(container.toString + " contains non-string element " + element.toString) }
    )

    val asListofListsOfStrings: PartialFunction[Any, List[List[String]]] = ensureElementsType(
      asListOfStrings,
      { case (container, element) => throw new ParseException("invalid drilldown query " + container.toString) }
    )

    val extractor = asListofListsOfStrings.Extractor
    getOption[Any](options, 'drilldown) match {
      case Some(extractor(value)) =>
        Some(value)
      // to convince compiler that we have exhaustive search
      case Some(_) =>
        None
      case None =>
        None
    }
  }

  /**
   * Returns the Option[value] of a `ranges` key from given map of options if it is in correct format.
   *
   * @param options: Map[Symbol, Any] - map of options to extract `ranges` key
   * @return An optional value of a `ranges` key as `Option[List[Product2[RangesName, List[Product2[RangesLabel, RangesQuery]]]]]`
   * @throws ParseException
   *
   * The function expects the `ranges` value to be in a following format
   *
   * ```erlang
   * -type name :: string().
   * -type label :: string().
   * -type query :: string().
   * [{name(), [
   *   {label(), query()}
   * ]}]
   * ```
   *
   * or the same in scala format
   *
   * ```scala
   * type Name = String
   * type Label = String
   * type Query = String
   * List[(Name, List(
   *   (Label, Query)
   * ))]
   * ```
   *
   */
  private[clouseau]type RangesLabel = String
  private[clouseau]type RangesQuery = String
  private[clouseau]type RangesName = String

  private[clouseau] def getRanges(options: Map[Symbol, Any]): Option[List[Product2[RangesName, List[Product2[RangesLabel, RangesQuery]]]]] = {
    val asQueries: PartialFunction[Any, List[Product2[RangesLabel, RangesQuery]]] = ensureElementsType(
      { case (label: RangesLabel, query: RangesQuery) => (label, query) },
      { case (_container, _element) => throw new ParseException("invalid ranges query") }
    )

    val asQueriesExtractor = asQueries.Extractor

    val asRange: PartialFunction[Any, List[Product2[RangesName, List[Product2[RangesLabel, RangesQuery]]]]] = ensureElementsType(
      { case (name: RangesName, asQueriesExtractor(queries)) => (name, queries) },
      { case (container, _element) => throw new ParseException(container.toString + " is not a valid ranges query") }
    ).orElse({ case notAList => throw new ParseException("invalid ranges query") })

    val extractor = asRange.Extractor

    getOption[Any](options, 'ranges) match {
      case Some(extractor(value)) =>
        Some(value)
      // to convince compiler that we have exhaustive search
      case Some(_) =>
        None
      case None =>
        None
    }
  }

  /**
   * Returns the Option[List[String]] of a given option key from a map of options if each element of a list is indeed a String.
   *
   * @param options: Map[Symbol, Any] - map of options to extract given key
   * @return An optional value of a given key as `Option[List[String]]`
   * @throws ParseException
   *
   */
  private[clouseau] def getListOfStringsOption(options: Map[Symbol, Any], field: Symbol): Option[List[String]] = {
    val asListOfStrings: PartialFunction[Any, List[String]] = ensureElementsType(
      { case string: String => string },
      { case (container, _element) => throw new ParseException(container.toString + " is not a valid " + field + " query") }
    ).orElse({ case notAList => throw new ParseException(notAList.toString + " is not a valid " + field + " query") })

    val extractor = asListOfStrings.Extractor
    getOption[Any](options, field) match {
      case Some(extractor(value)) =>
        Some(value)
      // to convince compiler that we have exhaustive search
      case Some(_) =>
        None
      case None =>
        None
    }
  }

  /**
   * Returns the Option[Set[String]] of a `include_fields` key from given map of options if each element of a list
   * is indeed a String.
   *
   * It does convert List[String] to Set[String] before returning the result. It also injects an "_id" key into Set[String].
   *
   * @param options: Map[Symbol, Any] - map of options to extract given key
   * @return An optional value of a `include_fields` key as `Option[Set[String]]`
   * @throws ParseException
   *
   */

  private[clouseau] def getIncludeFields(options: Map[Symbol, Any]): Option[Set[String]] = {
    getListOfStringsOption(options, 'include_fields).map(value => Set[String]() ++ ("_id" :: value).toSet)
  }

  /**
   * Returns the Option[List[Product2[Option[GroupName], List[Any]]]] of a `groups` key from given map of options
   * if each element of a list of tuples with arity 2 and first element is a String.
   * It does not check whether the second element of the tuple whether it is AnyRef or Any because of auto unboxing in scala.
   *
   * @param options: Map[Symbol, Any] - map of options to extract given key from
   * @return An optional value of a `groups` key as `Option[List[Product2[Option[GroupName], List[Any]]]]`
   * @throws ParseException
   *
   */

  private[clouseau]type GroupName = String
  private[clouseau] def getGroups(options: Map[Symbol, Any]): Option[List[Product2[Option[GroupName], List[Any]]]] = {
    val asGroup: PartialFunction[Any, List[Product2[Option[GroupName], List[Any]]]] = ensureElementsType(
      {
        case (name: GroupName, order: List[_]) => (Some(name), order)
        case ('null, order: List[_]) => (None, order)
      },
      { case (container, _element) => throw new ParseException(container.toString + " is not a valid groups query") }
    ).orElse({ case notAList => throw new ParseException("invalid groups query") })

    val extractor = asGroup.Extractor

    getOption[Any](options, 'groups) match {
      case Some(extractor(value)) =>
        Some(value)
      // to convince compiler that we have exhaustive search
      case Some(_) =>
        None
      case None =>
        None
    }
  }

  private[clouseau] def getOption[T](options: Map[Symbol, Any], field: Symbol): Option[T] = {
    // Unfortunately CouchDB sends 'nil over the wire
    options.get(field) match {
      case Some('nil) => None
      case Some(value) => Some(value.asInstanceOf[T])
      case None => None
    }
  }
}
