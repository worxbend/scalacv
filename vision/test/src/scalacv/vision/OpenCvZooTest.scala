package scalacv.vision

/** [[internal.OpenCvZoo]]: the mirror URLs, pinned to the exact strings the face models shipped with. */
class OpenCvZooTest extends munit.FunSuite:

  private val Media = "https://media.githubusercontent.com/media/opencv/opencv_zoo/"

  test("mirrors are the pinned commit, then main, on the LFS media host"):
    assertEquals(
      internal.OpenCvZoo.mirrors("abc123", "some_model", "model.onnx"),
      Seq(s"${Media}abc123/models/some_model/model.onnx", s"${Media}main/models/some_model/model.onnx")
    )

  test("FaceDetect.ModelUrls are unchanged"):
    assertEquals(
      FaceDetect.ModelUrls,
      Seq(
        s"${Media}f12e12798e8314f7c074a6656816c048dcc95b7a/models/face_detection_yunet/" +
          "face_detection_yunet_2023mar.onnx",
        s"${Media}main/models/face_detection_yunet/face_detection_yunet_2023mar.onnx"
      )
    )

  test("FaceRecognizer.ModelUrls are unchanged"):
    assertEquals(
      FaceRecognizer.ModelUrls,
      Seq(
        s"${Media}ba91a3b91d00d76e86540d4013f944bd6b514e39/models/face_recognition_sface/" +
          "face_recognition_sface_2021dec.onnx",
        s"${Media}main/models/face_recognition_sface/face_recognition_sface_2021dec.onnx"
      )
    )
