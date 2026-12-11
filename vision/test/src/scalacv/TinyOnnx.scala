package scalacv

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable.ArrayBuffer

/** A hand-rolled ONNX ModelProto writer — just enough protobuf to describe one operator.
  *
  * There is no protobuf dependency in this build and adding one to emit 106 bytes would be absurd, so the
  * three wire-format primitives are written out directly. Field numbers come from onnx.proto3: ModelProto
  * {ir_version=1, producer_name=2, graph=7, opset_import=8}, GraphProto {node=1, name=2, input=11,
  * output=12}, NodeProto {input=1, output=2, name=3, op_type=4}, ValueInfoProto {name=1, type=2}, TypeProto
  * {tensor_type=1}, Tensor {elem_type=1, shape=2}, TensorShapeProto {dim=1}, Dimension {dim_value=1}.
  */
private[scalacv] object TinyOnnx:

  /** Base-128 varint, little-endian groups, high bit set on all but the last. */
  private def varint(value: Long): Array[Byte] =
    val out = ArrayBuffer.empty[Byte]
    var x = value
    var more = true
    while more do
      var chunk = (x & 0x7f).toInt
      x = x >>> 7
      more = x != 0
      if more then chunk |= 0x80
      out += chunk.toByte
    out.toArray

  private def cat(parts: Array[Byte]*): Array[Byte] = Array.concat(parts*)

  /** Wire type 0: a varint field. */
  private def vi(field: Int, value: Long): Array[Byte] = cat(varint(field << 3), varint(value))

  /** Wire type 2: a length-delimited field. */
  private def ld(field: Int, payload: Array[Byte]): Array[Byte] =
    cat(varint((field << 3) | 2), varint(payload.length), payload)

  private def str(field: Int, s: String): Array[Byte] = ld(field, s.getBytes(UTF_8))

  /** A ValueInfoProto declaring a float tensor of a fixed shape. */
  private def valueInfo(field: Int, name: String, shape: Seq[Int]): Array[Byte] =
    val dims = cat(shape.map(d => ld(1, vi(1, d.toLong)))*)
    val tensorType = cat(vi(1, 1), ld(2, dims)) // elem_type = FLOAT
    ld(field, cat(str(1, name), ld(2, ld(1, tensorType))))

  /** A model whose whole graph is `out = Relu(in)` over a tensor of `shape`. */
  def relu(shape: Seq[Int]): Array[Byte] =
    val node = ld(1, cat(str(1, "in"), str(2, "out"), str(3, "relu"), str(4, "Relu")))
    val graph = cat(node, str(2, "g"), valueInfo(11, "in", shape), valueInfo(12, "out", shape))
    cat(
      vi(1, 7), // ir_version 7
      str(2, "scalacv"),
      ld(7, graph),
      ld(8, cat(str(1, ""), vi(2, 13))) // opset_import: default domain, version 13
    )
