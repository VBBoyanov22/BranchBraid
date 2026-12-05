"""Create a tiny, untrained fixture for offline integration tests (test dependency: onnx==1.17.0)."""
from pathlib import Path
import sys
import onnx
from onnx import TensorProto, helper
from tokenizers import Tokenizer, models, pre_tokenizers


def main(directory):
    directory.mkdir(parents=True, exist_ok=True)
    terms = ['[UNK]', 'query', 'passage', ':', 'alpha', 'beta', 'gamma']
    tokenizer = Tokenizer(models.WordLevel({term: i for i, term in enumerate(terms)}, unk_token='[UNK]'))
    tokenizer.pre_tokenizer = pre_tokenizers.Whitespace()
    tokenizer.save(str(directory / 'tokenizer.json'))
    weights = helper.make_tensor('vocabulary', TensorProto.FLOAT, [len(terms), 3], [0, 0, 0] * 4 + [1, 0, 0, 0, 1, 0, 0, 0, 1])
    graph = helper.make_graph([helper.make_node('Gather', ['vocabulary', 'input_ids'], ['last_hidden_state'])], 'fixed-vectors',
        [helper.make_tensor_value_info('input_ids', TensorProto.INT64, ['batch', 'length'])],
        [helper.make_tensor_value_info('last_hidden_state', TensorProto.FLOAT, ['batch', 'length', 3])], initializer=[weights])
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid('', 17)])
    model.ir_version = 9
    onnx.save(model, directory / 'model.onnx')


if __name__ == '__main__':
    main(Path(sys.argv[1]))
