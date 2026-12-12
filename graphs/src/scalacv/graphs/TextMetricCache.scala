package scalacv.graphs

import java.lang.Double as JDouble
import java.util.LinkedHashMap

import scalacv.*

/** Opt-in, session-owned text metrics for one stable backend. No cache is installed on the default renderer.
  * Pass this measurer to [[PictureLayout]] or return it from a custom [[Renderer.textMeasurer]].
  *
  * The backend must return the same metrics for a text/font/effective-scale key until [[clear]] is called.
  * Clear after changing backend configuration and at the end of a session to release retained text; this is
  * reference removal, not secure erasure. Do not share a cache across unrelated privacy domains.
  *
  * All operations, including backend measurements, are synchronized. Concurrent callers through this wrapper
  * are serialized; external backend mutation/access still needs caller coordination. Exceptions are not
  * cached. Least-recently-used entries are evicted to satisfy both limits. Characters are UTF-16 code units,
  * counted per key even when several keys share one string. Oversized texts bypass the cache without
  * eviction; a zero limit disables retention. The limits bound retained keys, not transient measurement
  * allocations.
  *
  * @throws IllegalArgumentException
  *   if `maxEntries` or `maxChars` is negative.
  */
final class TextMetricCache(
    backend: TextMeasurer,
    val maxEntries: Int = TextMetricCache.DefaultMaxEntries,
    val maxChars: Int = TextMetricCache.DefaultMaxChars
) extends TextMeasurer:
  require(maxEntries >= 0, s"maxEntries must be non-negative, got $maxEntries")
  require(maxChars >= 0, s"maxChars must be non-negative, got $maxChars")

  import TextMetricCache.{AccessOrder, InitialCapacity, LoadFactor}

  private case class Key(text: String, font: Font, scaleBits: Long)
  private val entries = new LinkedHashMap[Key, TextMetrics](InitialCapacity, LoadFactor, AccessOrder)
  private var characters = 0L

  /** The current number of retained metric keys. */
  def entryCount: Int = synchronized(entries.size())

  /** The total UTF-16 code units retained by the keys. */
  def retainedChars: Long = synchronized(characters)

  /** Invalidates every metric and drops every retained text reference. */
  def clear(): Unit = synchronized {
    entries.clear()
    characters = 0L
  }

  def measure(text: String, font: Font, scale: Double): TextMetrics = synchronized {
    if maxEntries == 0 || maxChars == 0 || text.length > maxChars then backend.measure(text, font, scale)
    else
      val key = Key(text, font, JDouble.doubleToRawLongBits(scale))
      val cached = entries.get(key)
      if cached != null then cached
      else
        val measured = backend.measure(text, font, scale)
        while entries.size() >= maxEntries || characters + text.length > maxChars do
          val oldest = entries.keySet().iterator()
          characters -= oldest.next().text.length
          oldest.remove()
        val _ = entries.put(key, measured)
        characters += text.length
        measured
  }

object TextMetricCache:

  /** The default limit on retained metric keys. */
  val DefaultMaxEntries: Int = 256

  /** The default limit on retained text, in UTF-16 code units. */
  val DefaultMaxChars: Int = 16384

  /** `LinkedHashMap`'s default sizing: the cache grows on demand up to its limits. */
  private inline val InitialCapacity = 16
  private inline val LoadFactor = 0.75f

  // Access order makes iteration start at the least-recently-used key, which eviction removes first.
  private inline val AccessOrder = true
