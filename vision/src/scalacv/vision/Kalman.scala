package scalacv.vision

import org.opencv.core.{Core, CvType, Mat}
import org.opencv.video.KalmanFilter

import scalacv.*

/** A constant-velocity Kalman filter over a 2D point — the smoother behind [[ObjectTracker]], useful on its
  * own to steady a jittery detection or to coast through a frame where the measurement dropped out.
  *
  * The state is position and velocity `(x, y, vx, vy)`; you [[predict]] the next position, then [[correct]]
  * it with a fresh measurement (or skip the correction if you have none this frame and trust the model). Owns
  * a native filter — **caller-owned**, [[close]] it. Stateful and **not safe to share across threads**; give
  * each thread its own, as with the detectors.
  */
final class Kalman private (private val handle: Managed[KalmanFilter]) extends AutoCloseable:

  /** Advances the model one step and returns the predicted position.
    *
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if the native prediction fails.
    */
  def predict(): Point =
    val filter = handle.get
    Cv.orThrow("KalmanFilter.predict")(Managed.use(filter.predict())(position))

  /** Folds `measurement` into the model and returns the corrected (smoothed) position.
    *
    * @throws IllegalArgumentException
    *   if `measurement` is not finite — a NaN or infinite value would poison the filter state for good.
    * @throws java.lang.IllegalStateException
    *   after [[close]].
    * @throws CvError.NativeCall
    *   if the native correction fails.
    */
  def correct(measurement: Point): Point =
    require(
      measurement.x.toFloat.isFinite && measurement.y.toFloat.isFinite,
      s"measurement must be finite within Float range, got $measurement"
    )
    val filter = handle.get
    val staged = Mats.fillNative("KalmanFilter.correct")(Mat(2, 1, CvType.CV_32F)):
      _.put(0, 0, measurement.x, measurement.y): Unit
    Managed.use(staged): z =>
      Cv.orThrow("KalmanFilter.correct")(Managed.use(filter.correct(z))(position))

  /** Releases the native filter. Idempotent; later [[predict]] and [[correct]] calls throw. */
  def close(): Unit = handle.release()

  /** The `(x, y)` position held in the first two rows of a state column. */
  private def position(state: Mat): Point = Point(state.get(0, 0)(0), state.get(1, 0)(0))

object Kalman:

  private given Releasable[KalmanFilter] = Releasable.nativeHandle

  /** A filter tracking `initial`, ready to [[Kalman.predict]]. `processNoise` is how much the model is
    * allowed to drift (larger ⇒ more responsive, more jitter); `measurementNoise` is how much the
    * measurements are trusted (larger ⇒ smoother, laggier).
    *
    * @throws IllegalArgumentException
    *   if `initial` is not finite, or either noise is not a finite positive number.
    * @throws CvError.NativeCall
    *   if OpenCV cannot create or set up the native filter.
    */
  def point(initial: Point, processNoise: Double = 1e-2, measurementNoise: Double = 1e-1): Kalman =
    require(
      initial.x.toFloat.isFinite && initial.y.toFloat.isFinite,
      s"initial must be finite within Float range, got $initial"
    )
    require(
      processNoise.toFloat.isFinite && processNoise.toFloat > 0,
      s"processNoise must be finite and positive within Float range, got $processNoise"
    )
    require(
      measurementNoise.toFloat.isFinite && measurementNoise.toFloat > 0,
      s"measurementNoise must be finite and positive within Float range, got $measurementNoise"
    )
    // Owned from construction: if any of the get_*/put setup below throws, the filter is freed rather than
    // stranded (it holds no public release(), so a leak would need the delete bridge to reclaim).
    val handle =
      internal.NativeFactory.managed("KalmanFilter", "OpenCV returned no Kalman filter")(
        KalmanFilter(4, 2, 0)
      )
    Cleanup.releasingOnFailure(handle.release()):
      val kf = handle.get
      Cv.orThrow("Kalman.point"):
        // Constant-velocity transition: x += vx, y += vy each step (dt = 1).
        Managed.use(kf.get_transitionMatrix()): t =>
          t.put(0, 0, 1.0, 0, 1.0, 0, 0, 1.0, 0, 1.0, 0, 0, 1.0, 0, 0, 0, 0, 1.0): Unit
        // Measurement observes position only: the 2×4 identity picks x and y out of the state.
        Managed.use(kf.get_measurementMatrix())(Core.setIdentity(_))
        Managed.use(kf.get_processNoiseCov())(Core.setIdentity(_, Scalar(processNoise).toCv))
        Managed.use(kf.get_measurementNoiseCov())(Core.setIdentity(_, Scalar(measurementNoise).toCv))
        Managed.use(kf.get_errorCovPost())(Core.setIdentity(_, Scalar(1.0).toCv))
        Managed.use(kf.get_statePost())(_.put(0, 0, initial.x, initial.y, 0.0, 0.0): Unit)
      new Kalman(handle)
