"""编译 Gemma 4 E2B 的文字部分，让它在天机 9500 的 NPU 上运行。只能在 Linux x86-64 上用。"""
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


def annotate(title, text):
    """写成 GitHub 的错误注释，不登录也能看到。"""
    text = text.strip()[-6000:].replace("%", "%25").replace("\r", "").replace("\n", "%0A")
    print(f"::error title={title}::{text}", flush=True)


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
    try:
        from litert_torch.generative.export_hf.experimental.litert_lm_npu_compiler import litert_lm_npu_compiler

        litert_lm_npu_compiler.compile_litertlm(
            input_litertlm=SOURCE, output_litertlm=OUTPUT, backend="mediatek", soc_model=SOC, compile_configs=CONFIGS,
        )
    except Exception as error:
        explain(error)
        raise


def verify():
    """数一数每个部分有多少交给 NPU 的分区。文字部分一个都没有，就是没编译成。"""
    import tomllib

    from ai_edge_litert.tools import flatbuffer_utils
    from litert_lm_builder import litertlm_peek

    schema = flatbuffer_utils.schema_fb
    counts = {}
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
            print(f"{section['model_type']:<22} 子图 {model.SubgraphsLength():>3}  NPU 分区 {npu:>4}  其余运算 {total - npu:>5}")
    if not counts.get("prefill_decode"):
        sys.exit("文字部分没有交给 NPU，编译没有成功")
    print(f"\n{OUTPUT.name}\n大小 {OUTPUT.stat().st_size} 字节\nSHA-256 {sha256(OUTPUT)}")


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    {"download": download, "compile": lambda: (link_sdk(), compile_model()), "verify": verify}[sys.argv[1]]()
