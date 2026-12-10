package scalacv.vision.internal

import scalacv.CvError

/** The one shape every "this model's output is not what this decoder reads" failure takes in this module.
  *
  * A wrong model still runs; it just hands back a tensor of the wrong shape. Each decoder checks that shape
  * and reports a mismatch as a [[CvError.NativeCall]] naming the decode step, with the detail on an
  * `IllegalStateException` cause, so callers handle every malformed-output case the same way.
  */
private[vision] object ModelOutput:

  /** The error for a model output that does not match what `operation` decodes. */
  def mismatch(operation: String, detail: String): CvError =
    CvError.NativeCall(operation, IllegalStateException(detail))
