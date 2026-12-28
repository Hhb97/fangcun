"""编译 Gemma 4 E2B 的文字部分，让它在天玑 9500 的 NPU 上运行。只能在 Linux x86-64 上用。"""
import collections
import hashlib
import logging
import pathlib
import re
import subprocess
import sys
import tempfile
import traceback

SOURCE_URL = (
    "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/"
    "c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it_NPU_Uncompiled.litertlm"
)
SOURCE_SHA256 = "b4f86de05f54bda24e8633ef20375b81b3fcc5dace7c6ac9f4269644267ca4aa"
SOC = "MT6993"
WORK = pathlib.Path("work")
WIDENED = WORK / "widened.litertlm"
SOURCE = WORK / "gemma-4-E2B-it_NPU_Uncompiled.litertlm"
OUTPUT = WORK / f"gemma-4-E2B-it_MediaTek_{SOC}.litertlm"

# 文字部分用 litert-torch 自带的联发科默认选项。
# 看图和语音不编译：方寸让它们在 CPU 上运行，编译成 NPU 专用的以后就不能这样用了。
CONFIGS = {
    "prefill_decode": {
        "compile": True,
        "flags": [
            "--mediatek_enable_gemma_compiler_optimizations=true",
            "--mediatek_performance_mode_type=turbo_boost",
            "--mediatek_enable_l1_cache_optimizations=true",
            "--mediatek_optimization_hint=low_latency",
        ],
    },
    "vision_encoder": {"compile": False},
    "audio_encoder_hw": {"compile": False},
}


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        while block := file.read(1 << 22):
            digest.update(block)
    return digest.hexdigest()


def download():
    WORK.mkdir(exist_ok=True)
    subprocess.run(["curl", "-fsSL", "--retry", "5", "-o", str(SOURCE), SOURCE_URL], check=True)
    actual = sha256(SOURCE)
    if actual != SOURCE_SHA256:
        sys.exit(f"源文件校验值不对：{actual}")
    print(f"源文件 {SOURCE.stat().st_size / 1e6:.0f} MB，校验值正确")


def widen_int2(packed, count):
    """2 位有符号整数换成 4 位，数值不变。都是低位在前。"""
    import numpy as np

    values = np.arange(256)[:, None] >> np.array([0, 2, 4, 6]) & 3
    nibbles = np.where(values > 1, values + 12, values)  # 2、3 表示 -2、-1，4 位时写成 14、15
    table = (nibbles[:, [0, 2]] | nibbles[:, [1, 3]] << 4).astype(np.uint8)
    return table[packed].reshape(-1)[: (count + 1) // 2]


def unpack(packed, bits, count):
    """展开成普通整数，用来核对。"""
    import numpy as np

    values = (packed[:, None] >> np.arange(0, 8, bits, dtype=np.uint8) & (2**bits - 1)).reshape(-1)[:count].astype(np.int8)
    return np.where(values >= 2 ** (bits - 1), values - 2**bits, values)


def widen():
    """联发科的编译插件处理不了 2 位的权重（“when needing 0”），先换成 4 位再打包。只动文字部分。"""
    import math
    import tomllib

    import numpy as np
    from ai_edge_litert.tools import flatbuffer_utils
    from litert_lm_builder import litertlm_builder, litertlm_peek

    types = flatbuffer_utils.schema_fb.TensorType
    with tempfile.TemporaryDirectory(dir=WORK) as folder:
        folder = pathlib.Path(folder)
        litertlm_peek.peek_litertlm_file(str(SOURCE), str(folder), sys.stdout)
        SOURCE.unlink()
        sections = tomllib.loads((folder / "model.toml").read_text())["section"]
        path = folder / next(x["data_path"] for x in sections if x.get("model_type") == "prefill_decode")
        before = path.stat().st_size
        model = flatbuffer_utils.read_model(str(path))

        users = collections.defaultdict(list)
        for graph in model.subgraphs:
            for tensor in graph.tensors:
                users[tensor.buffer].append(tensor)
        widened = elements = 0
        for index, tensors in users.items():
            if not any(tensor.type == types.INT2 for tensor in tensors):
                continue
            data = model.buffers[index].data
            if data is None or len(data) == 0:
                sys.exit("有 2 位的张量不是权重，不能只改权重")
            counts = {math.prod(tensor.shape) for tensor in tensors}
            if len(counts) != 1 or any(tensor.type != types.INT2 for tensor in tensors):
                sys.exit("几个张量共用同一份权重，但类型或大小不同")
            count = counts.pop()
            old = np.frombuffer(data, dtype=np.uint8)
            if len(old) != (count + 3) // 4:
                sys.exit(f"权重长度不对：{len(old)} 字节，{count} 个值")
            new = widen_int2(old, count)
            step = 1 << 24  # 分段核对，省内存
            for start in range(0, count, step):
                size = min(step, count - start)
                if not np.array_equal(unpack(old[start // 4 : (start + size + 3) // 4], 2, size), unpack(new[start // 2 : (start + size + 1) // 2], 4, size)):
                    sys.exit("换算后数值变了")
            model.buffers[index].data = new
            for tensor in tensors:
                tensor.type = types.INT4
            widened += 1
            elements += count
        for buffer in model.buffers:
            # 其余的也转成数组，否则写文件时会一个字节一个字节地处理
            if buffer.data is not None and not isinstance(buffer.data, np.ndarray):
                buffer.data = np.frombuffer(buffer.data, dtype=np.uint8)
        flatbuffer_utils.write_model(model, str(path))
        annotate("2 位换成 4 位", f"{widened} 份权重，共 {elements} 个值，全部核对一致；文字部分从 {before / 1e6:.0f} MB 变成 {path.stat().st_size / 1e6:.0f} MB", "notice")
        with open(WIDENED, "wb") as file:
            litertlm_builder.LitertLmFileBuilder.from_toml_file(str(folder / "model.toml")).build(file, weights_in_model_graph=True)


def link_sdk():
    """2.5.0 的编译插件只在当前目录的 external/ 下找 NeuronAdapter（google-ai-edge/LiteRT#13391）。"""
    import ai_edge_litert_sdk_mediatek as sdk

    root = pathlib.Path(sdk.path_to_sdk_libs("v9")).parent.parent
    if not (root / "host/lib/libneuron_adapter.so").exists():
        sys.exit(f"没有找到 NeuroPilot SDK：{root}")
    link = pathlib.Path("external/neuro_pilot/v9_latest")
    link.parent.mkdir(parents=True, exist_ok=True)
    if not link.exists():
        link.symlink_to(root, target_is_directory=True)
    print(f"NeuroPilot SDK：{root.name}")


def annotate(title, text, level="error"):
    """写成 GitHub 的注释，不登录也能看到。"""
    text = text.strip()[-6000:].replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    print(f"::{level} title={title}::{text}", flush=True)


def explain(error):
    """编译插件把详细的报错写在临时文件里。同样的行可能有几千条，只留一条并记下次数。"""
    annotate("异常", "".join(traceback.format_exception(error)))
    for file in pathlib.Path(tempfile.gettempdir()).glob("*.error"):
        lines = file.read_text(errors="replace").splitlines()
        counts = collections.Counter(re.sub(r"\d+", "N", line) for line in lines)
        errors = {}
        for line in lines:
            if re.search(r"error|fail|unsupported|not support|└|├|abort|signal|usage", line, re.I):
                errors.setdefault(re.sub(r"\d+", "N", line), line)
        annotate("报错汇总", "\n".join(f"{counts[key]}x {line[:300]}" for key, line in list(errors.items())[:40]))
        annotate("最后的日志", "\n".join(line[:300] for line in lines[-45:]))


def compile_model():
    from litert_torch.generative.export_hf.experimental.litert_lm_npu_compiler import litert_lm_npu_compiler

    link_sdk()
    litert_lm_npu_compiler.compile_litertlm(
        input_litertlm=WIDENED, output_litertlm=OUTPUT, backend="mediatek", soc_model=SOC, compile_configs=CONFIGS,
    )


def verify():
    """数一数每个部分有多少交给 NPU 的分区。文字部分一个都没有，就是没编译成。"""
    import tomllib

    from ai_edge_litert.tools import flatbuffer_utils
    from litert_lm_builder import litertlm_peek

    schema = flatbuffer_utils.schema_fb
    counts, report = {}, []
    with tempfile.TemporaryDirectory(dir=WORK) as folder:
        litertlm_peek.peek_litertlm_file(str(OUTPUT), folder, sys.stdout)
        sections = tomllib.loads((pathlib.Path(folder) / "model.toml").read_text())["section"]
        for section in sections:
            if section.get("section_type") != "TFLiteModel":
                continue
            model = schema.Model.GetRootAsModel((pathlib.Path(folder) / section["data_path"]).read_bytes(), 0)
            npu = total = 0
            for i in range(model.SubgraphsLength()):
                graph = model.Subgraphs(i)
                total += graph.OperatorsLength()
                for j in range(graph.OperatorsLength()):
                    code = model.OperatorCodes(graph.Operators(j).OpcodeIndex())
                    npu += code.BuiltinCode() == schema.BuiltinOperator.CUSTOM and code.CustomCode() == b"DISPATCH_OP"
            counts[section["model_type"]] = npu
            report.append(f"{section['model_type']:<22} 子图 {model.SubgraphsLength():>3}  NPU 分区 {npu:>4}  其余运算 {total - npu:>5}")
    if not counts.get("prefill_decode"):
        sys.exit("文字部分没有交给 NPU，编译没有成功")
    report += [OUTPUT.name, f"大小 {OUTPUT.stat().st_size} 字节", f"SHA-256 {sha256(OUTPUT)}"]
    annotate("编译结果", "\n".join(report), "notice")


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    try:
        {"download": download, "widen": widen, "compile": compile_model, "verify": verify}[sys.argv[1]]()
    except Exception as error:
        explain(error)
        raise
