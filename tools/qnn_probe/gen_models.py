"""Writes the test models the QNN probe runs: the flow-network-sized stack (five 3x3 convolutions,
6 -> 24 -> 24 -> 24 -> 24 -> 4 channels) as float and as int8 (QDQ), at 160x96 and 320x180.
Run: python gen_models.py  (needs numpy, onnx, onnxruntime), then copy models/*.onnx to app/src/main/assets/."""
import os
import numpy as np, onnx
from onnx import helper, TensorProto, numpy_helper
from onnxruntime.quantization import quantize_static, CalibrationDataReader, QuantType, QuantFormat

rng = np.random.default_rng(1)
chs = [6, 24, 24, 24, 24, 4]

def build(h, w):
    nodes, inits, prev = [], [], 'x'
    for i in range(5):
        W = (rng.standard_normal((chs[i + 1], chs[i], 3, 3)) * 0.15).astype(np.float32)
        B = (rng.standard_normal(chs[i + 1]) * 0.01).astype(np.float32)
        inits += [numpy_helper.from_array(W, f'w{i}'), numpy_helper.from_array(B, f'b{i}')]
        nodes.append(helper.make_node('Conv', [prev, f'w{i}', f'b{i}'], [f'c{i}'], pads=[1, 1, 1, 1], kernel_shape=[3, 3]))
        if i < 4:
            nodes.append(helper.make_node('Relu', [f'c{i}'], [f'r{i}'])); prev = f'r{i}'
        else:
            prev = f'c{i}'
    g = helper.make_graph(nodes, 'flow', [helper.make_tensor_value_info('x', TensorProto.FLOAT, [1, 6, h, w])],
                          [helper.make_tensor_value_info(prev, TensorProto.FLOAT, [1, 4, h, w])], inits)
    m = helper.make_model(g, opset_imports=[helper.make_opsetid('', 13)]); m.ir_version = 8
    return m

class Reader(CalibrationDataReader):
    def __init__(self, h, w): self.d = iter([{'x': rng.random((1, 6, h, w), dtype=np.float32)} for _ in range(8)])
    def get_next(self): return next(self.d, None)

os.makedirs('models', exist_ok=True)
for h, w in [(96, 160), (180, 320)]:
    f = f'models/f_{w}.onnx'
    onnx.save(build(h, w), f)
    quantize_static(f, f'models/q_{w}.onnx', Reader(h, w), quant_format=QuantFormat.QDQ,
                    activation_type=QuantType.QUInt8, weight_type=QuantType.QUInt8)
