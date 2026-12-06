#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
VideoMind AI - 字幕流水线统一入口

    mp4
     -> [1] 抽音频 / VAD / ASR        vad_route_asr.py
     -> [2] 幻觉句清洗                 postprocess_asr.py
     -> [3] 长句切字幕句               split_subtitle_cues.py
     -> [4] Qwen 批量翻译              ollama_translate_subtitles.py
     -> [5] 导出 SRT / VTT             export_bilingual_srt.py

为什么要这一层
--------------
真相是五个脚本本来就能串，但直接让 Java 依次调五次会有三个问题：

1. 中间产物路径、临时目录清理、每一步的参数，全散在 Java 里；
2. 进度只能靠"第几步做完了"，做 ASR 的十分钟里进度条纹丝不动；
3. 哪一步失败，Java 拿到的是"exit code 1"，不知道是 FFmpeg 挂了还是翻译挂了。

所以加这层薄封装，把三件事收敛掉：串命令、算进度、定错误码。

对 Java 的承诺（只有三条）
--------------------------
1) 一条命令：
       python pipeline.py --input xxx.mp4 --source ja --target zh \
                          --workdir D:\\videomind\\work\\tsk_xxx \
                          --output D:\\videomind\\work\\tsk_xxx\\result.json

2) 进度从 stdout 读，一行一个 JSON：
       @@PROGRESS@@ {"stage": "ASR", "progress": 42, "detail": "chunk 21/51"}
   除了这行，stdout 不会有任何别的输出。其余日志全部走 stderr。

3) 失败时退出码非 0，且最后一行是：
       @@ERROR@@ {"code": 50002, "stage": "ASR", "message": "..."}
   code 与《前端接口契约》的错误码表完全一致。

本文件刻意不 import 任何重依赖（不碰 torch / faster_whisper / requests）。
它只做 subprocess 调度，所以用哪个 venv 的解释器启动都能正常工作。
真正需要 GPU 的那一步，交给对应 venv 的子进程去做。
"""

from __future__ import annotations

import argparse
import collections
import json
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Callable
from urllib.parse import quote

from subtitle_text_layout import wrap_text


def configure_utf8_console() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")


configure_utf8_console()

# ---------------------------------------------------------------------------
# 常量
# ---------------------------------------------------------------------------

SCRIPT_DIR = Path(__file__).resolve().parent

# 两个虚拟环境分工明确：
#   .venv             faster-whisper，只负责 Silero VAD 预分析
#   .venv-qwen-asr    Qwen3-ASR + Qwen3-ForcedAligner，负责所有源语言识别
#
# 两个阶段由不同子进程串行执行，不同时加载模型，避免 8GB 显存争抢。
WHISPER_VENV = os.environ.get("VIDEOMIND_WHISPER_VENV", ".venv")
QWEN_ASR_VENV = os.environ.get("VIDEOMIND_QWEN_ASR_VENV", ".venv-qwen-asr")

# 错误码，与《前端接口契约》第 1.2 节一一对应
E_INVALID_PARAM = 40001        # 参数错误
E_UNSUPPORTED_FORMAT = 40003   # 文件格式不支持
E_INVALID_LANGUAGE = 40004     # 语言不支持
E_FILE_EMPTY = 40005           # 文件为空
E_ASR_FAILED = 50002           # 语音识别失败
E_TRANSLATE_FAILED = 50003     # 翻译失败
E_WORKER_TIMEOUT = 50004       # 超时
E_MEDIA_ERROR = 50006          # 视频无法解析
E_MODEL_UNAVAILABLE = 50007    # 模型不可用

ALLOWED_SOURCE = {"auto", "zh", "yue", "en", "ja", "ko"}
ALLOWED_TARGET = {"zh", "en", "ja", "ko"}
ALLOWED_EXT = {".mp4", ".mov", ".mkv", ".mp3", ".wav", ".m4a", ".flac", ".aac", ".webm"}
OLLAMA_MODEL = "qwen3.5:9b"

# 切分策略取 VideoLingo 的"静默优先 + 边缘修剪"，但窗口长度不能照抄它的 30 分钟。
#
# 实测（同一段日语，CPU int8，faster-whisper-large-v3-turbo）：
#   12 秒窗口 → 单独识别成「マチチューカン」，错
#   25 秒窗口 → 「町中華」正确，词级时间戳正常（每段 5~21 个词）
#   28 秒窗口 → 「町中古」，错
#   90 秒 / 427 秒 → 词级时间戳整体退化成"每段 1.4 秒、1 个词"，字幕时间轴全错
#
# 原因：faster-whisper 在输入超过约 30 秒时 add_word_timestamps 会退化，
# 把整段日文当成一个超长 word，再被 hack 成 end - 1.4 秒。
# VideoLingo 之所以敢用 30 分钟，是因为它另外用 whisperX 做强制对齐，
# 不依赖 Whisper 自带的词时间戳。我们没有那一步，所以窗口必须压在 30 秒以内。
MAX_CHUNK_SECONDS = {
    "ja": 25.0,
    "zh": 25.0,
    "yue": 25.0,
    "auto": 25.0,
}
DEFAULT_MAX_CHUNK_SECONDS = 25.0


# ---------------------------------------------------------------------------
# 进度与错误输出
# ---------------------------------------------------------------------------

def emit_progress(stage: str, progress: float, detail: str = "") -> None:
    """往 stdout 打一行进度。Java 侧只认这个前缀。"""
    payload: dict[str, object] = {
        "stage": stage,
        "progress": max(0, min(100, int(round(progress)))),
    }
    if detail:
        payload["detail"] = detail
    print("@@PROGRESS@@ " + json.dumps(payload, ensure_ascii=False), flush=True)


def fail(code: int, stage: str, message: str) -> "NoReturn":  # noqa: F821
    """打印结构化错误并以非 0 退出。"""
    print(
        "@@ERROR@@ " + json.dumps({"code": code, "stage": stage, "message": message}, ensure_ascii=False),
        flush=True,
    )
    sys.exit(1)


# ---------------------------------------------------------------------------
# 子进程执行：一边读 stdout 算进度，一边限时，超时就杀掉
# ---------------------------------------------------------------------------

class StepTimeout(RuntimeError):
    pass


class StepError(RuntimeError):
    """
    子进程非 0 退出。

    光有退出码 1 没用，分不清是显卡挂了还是视频坏了。
    所以把输出尾部一起带上来，让上层能按关键词判定真实原因。
    """

    def __init__(self, stage: str, code: int, tail: list[str]):
        super().__init__(f"{stage} 子进程退出码 {code}")
        self.stage = stage
        self.code = code
        self.tail = tail


def run_step(
    cmd: list[str],
    stage: str,
    log_fp,
    on_line: Callable[[str], None] | None = None,
    timeout: float | None = None,
) -> list[str]:
    """
    跑一个子进程，把它输出的每一行做三件事：写日志文件、转发到 stderr、交给 on_line 解析进度。

    为什么不用 subprocess.run：
    它要等进程结束才能拿到输出，ASR 跑十分钟里就完全盲了。
    这里用一条读线程把行塞进队列，主线程带着超时去取，才能既实时又可控。

    为什么读线程 + 队列而不是直接 for line in proc.stdout：
    for 循环会阻塞在 read() 上，进程卡死不输出时，超时判断永远轮不到。
    队列的 get(timeout=1) 每一秒都会醒一次，用来检查是否超时。

    返回值是最后几十行输出。失败时上层靠它判断"cublas 缺失"和"moov atom 找不到"的区别。
    """
    env = dict(os.environ)
    # 子进程里 stdout 必须是 UTF-8，否则中文路径或中文日志会直接 UnicodeEncodeError
    env["PYTHONIOENCODING"] = "utf-8"
    env["PYTHONUTF8"] = "1"

    # 把 pip 装的 CUDA DLL 目录塞进 PATH，否则 CTranslate2 找不到 cublas64_12.dll
    dll_dirs = cuda_dll_paths()
    if dll_dirs:
        env["PATH"] = os.pathsep.join(dll_dirs + [env.get("PATH", "")])

    proc = subprocess.Popen(
        cmd,
        cwd=str(SCRIPT_DIR),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,   # stderr 并到 stdout，保证日志顺序不乱
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        env=env,
    )

    lines: "queue.Queue[str | None]" = queue.Queue()
    tail: "collections.deque[str]" = collections.deque(maxlen=60)

    def handle(line: str) -> None:
        log_fp.write(line + "\n")
        log_fp.flush()
        tail.append(line)
        print(line, file=sys.stderr, flush=True)
        if on_line is not None:
            on_line(line)

    def reader() -> None:
        try:
            assert proc.stdout is not None
            for raw in proc.stdout:
                lines.put(raw.rstrip("\r\n"))
        except Exception:  # 进程被 kill 时管道会断，这里吞掉
            pass
        finally:
            lines.put(None)  # 哨兵：表示输出结束

    threading.Thread(target=reader, daemon=True).start()

    started = time.monotonic()
    while True:
        remaining = None if timeout is None else timeout - (time.monotonic() - started)
        if remaining is not None and remaining <= 0:
            proc.kill()
            proc.wait()
            raise StepTimeout(f"{stage} 超过 {int(timeout)} 秒未完成")

        try:
            line = lines.get(timeout=1.0 if remaining is None else min(1.0, max(0.05, remaining)))
        except queue.Empty:
            # 这一秒没有新行；如果进程已经退出且队列空了，就收工
            if proc.poll() is not None:
                try:
                    while True:
                        line = lines.get_nowait()
                        if line is None:
                            break
                        handle(line)
                except queue.Empty:
                    pass
                break
            continue

        if line is None:
            break

        handle(line)

    code = proc.wait()
    if code != 0:
        raise StepError(stage, code, list(tail))
    return list(tail)


# ---------------------------------------------------------------------------
# 环境探测
# ---------------------------------------------------------------------------

def venv_python(venv_name: str) -> Path:
    """
    找虚拟环境里的解释器。
    传相对名（.venv）时按脚本目录找；传绝对路径时直接用，方便代码和资源分开放。
    Windows 是 Scripts/python.exe，Linux 是 bin/python。
    """
    base = Path(venv_name)
    if not base.is_absolute():
        base = SCRIPT_DIR / base
    for candidate in (base / "Scripts" / "python.exe", base / "bin" / "python"):
        if candidate.exists():
            return candidate
    raise FileNotFoundError(f"找不到虚拟环境解释器：{base}")


def check_module(python: Path, module: str) -> bool:
    """问一句"这个 venv 里有没有装某个包"，装没装决定用哪个解释器。"""
    result = subprocess.run(
        [str(python), "-c", f"import importlib.util,sys;sys.exit(0 if importlib.util.find_spec('{module}') else 1)"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return result.returncode == 0


def cuda_dll_paths(venv_name: str = WHISPER_VENV) -> list[str]:
    """
    pip 装的 nvidia-cublas-cu12 / nvidia-cudnn-cu12 把 DLL 放在
    site-packages\\nvidia\\<name>\\bin 下面，而 Windows 的 DLL 搜索不会扫 site-packages。

    所以即使包"装了"，CTranslate2 依然会报：
        Library cublas64_12.dll is not found or cannot be loaded

    解决方式就是把这些 bin 目录塞进子进程的 PATH。这是 PyTorch 内部也在做的事，
    只是 faster-whisper 走的 CTranslate2 不会替你做。
    """
    candidates = [
        SCRIPT_DIR / venv_name / "Lib" / "site-packages" / "nvidia",          # Windows
        SCRIPT_DIR / venv_name / "lib" / f"python{sys.version_info.major}.{sys.version_info.minor}"
        / "site-packages" / "nvidia",                                          # Linux
    ]
    paths: list[str] = []
    for root in candidates:
        if not root.is_dir():
            continue
        for package in sorted(root.iterdir()):
            if not package.is_dir():
                continue
            for folder in ("bin", "lib"):
                target = package / folder
                if target.is_dir():
                    paths.append(str(target))
        break
    return paths


def detect_cuda() -> bool:
    """
    这台机器有没有能给 CTranslate2 用的 NVIDIA 显卡。

    为什么要探测而不是让 CTranslate2 自己试：
    没有显卡时它不会老实报"没有 GPU"，而是抛 cublas64_12.dll 加载失败，
    看起来像环境坏了，其实只是没卡。先问一句 nvidia-smi 最省事。
    """
    try:
        result = subprocess.run(
            ["nvidia-smi", "--query-gpu=name", "--format=csv,noheader"],
            capture_output=True,
            text=True,
            timeout=10,
        )
        return result.returncode == 0 and bool(result.stdout.strip())
    except Exception:
        return False


def ollama_reachable(base_url: str) -> bool:
    """用标准库探一下 Ollama 端口，避免跑到翻译那一步才发现模型服务没开。"""
    import urllib.request

    try:
        with urllib.request.urlopen(base_url.rstrip("/") + "/api/tags", timeout=5) as resp:
            return resp.status == 200
    except Exception:
        return False


def unload_ollama_model(base_url: str) -> None:
    """Ask Ollama to release the translation model before GPU ASR starts."""
    import urllib.request

    payload = json.dumps({"model": OLLAMA_MODEL, "keep_alive": 0}).encode("utf-8")
    request = urllib.request.Request(
        base_url.rstrip("/") + "/api/generate",
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            response.read()
        print(f"[info] Ollama 已释放 {OLLAMA_MODEL} 显存", file=sys.stderr, flush=True)
    except Exception as exc:
        print(f"[warn] 释放 Ollama 显存失败：{exc}", file=sys.stderr, flush=True)


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="VideoMind 字幕流水线：视频进，双语字幕出",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--input", type=Path, required=True, help="输入视频或音频")
    parser.add_argument("--source", default="ja", choices=sorted(ALLOWED_SOURCE), help="源语言")
    parser.add_argument("--target", default="zh", choices=sorted(ALLOWED_TARGET), help="目标语言")
    parser.add_argument("--subtitles", type=Path, help="导入已有 SRT，跳过 ASR 和自动分句")
    parser.add_argument("--task-id", help="对外任务号，用于生成字幕下载地址")
    parser.add_argument("--workdir", type=Path, help="中间产物目录，不传则用临时目录")
    parser.add_argument("--output", type=Path, help="最终结果 json，默认 <workdir>/result.json")
    parser.add_argument("--glossary", type=Path, help="术语表 json")
    parser.add_argument(
        "--model", type=Path,
        default=Path(
            os.environ.get(
                "VIDEOMIND_MODEL_DIR",
                str(SCRIPT_DIR / "models" / "faster-whisper-large-v3-turbo"),
            )
        ),
        help="faster-whisper 模型目录；也可用环境变量 VIDEOMIND_MODEL_DIR 指定",
    )
    parser.add_argument("--ffmpeg", help="ffmpeg.exe 路径，不传由脚本自己找")
    parser.add_argument(
        "--qwen-asr-model",
        type=Path,
        default=Path(
            os.environ.get(
                "VIDEOMIND_QWEN_ASR_MODEL",
                str(SCRIPT_DIR / "models" / "Qwen3-ASR-0.6B"),
            )
        ),
    )
    parser.add_argument(
        "--qwen-aligner-model",
        type=Path,
        default=Path(
            os.environ.get(
                "VIDEOMIND_QWEN_ALIGNER_MODEL",
                str(SCRIPT_DIR / "models" / "Qwen3-ForcedAligner-0.6B"),
            )
        ),
    )
    parser.add_argument("--device", default="auto", choices=["auto", "cuda", "cpu"],
                        help="auto 会探测 nvidia-smi：有显卡走 GPU，没有就走 CPU")
    parser.add_argument("--compute-type", help="不传则自动选：cuda 用 float16，cpu 用 int8")
    parser.add_argument("--batch-size", type=int, default=8, help="翻译每批条数")
    parser.add_argument("--ollama", default="http://127.0.0.1:11434")
    parser.add_argument("--max-chunk-seconds", type=float, help="覆盖 VAD 最大段长")
    parser.add_argument("--timeout-scale", type=float, default=4.0,
                        help="超时系数：允许耗时 = 视频时长 × 系数 + 300 秒")
    parser.add_argument("--clean", action="store_true", help="结束后删除 workdir")
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    total_started = time.monotonic()

    # 设备与精度：auto 时按有没有显卡决定。
    # CPU 上 int8 是 faster-whisper 最稳的组合，比 float32 快 3 倍左右、精度损失很小。
    if args.device == "auto":
        args.device = "cuda" if detect_cuda() else "cpu"
    if not args.compute_type:
        args.compute_type = "float16" if args.device == "cuda" else "int8"

    emit_progress("PREPARE", 0, "校验输入")

    # ---------------- 输入校验 ----------------
    input_path: Path = args.input.expanduser().resolve()
    if not input_path.exists():
        fail(E_INVALID_PARAM, "PREPARE", f"输入文件不存在：{input_path}")
    if input_path.stat().st_size == 0:
        fail(E_FILE_EMPTY, "PREPARE", f"输入文件为空：{input_path}")
    if input_path.suffix.lower() not in ALLOWED_EXT:
        fail(E_UNSUPPORTED_FORMAT, "PREPARE", f"不支持的格式：{input_path.suffix}")

    subtitles_path = args.subtitles.expanduser().resolve() if args.subtitles else None
    if subtitles_path is not None and args.source == "auto":
        fail(
            E_INVALID_PARAM,
            "PREPARE",
            "导入 SRT 时必须明确选择源语言，不能使用自动检测",
        )
    if subtitles_path is not None and not subtitles_path.exists():
        fail(E_INVALID_PARAM, "PREPARE", f"字幕文件不存在：{subtitles_path}")

    # ---------------- 工作目录 ----------------
    workdir = (args.workdir or Path(tempfile_mkdtemp())).expanduser().resolve()
    workdir.mkdir(parents=True, exist_ok=True)
    public_task_id = quote(args.task_id or workdir.name, safe="")
    download_base = f"/api/tasks/{public_task_id}/subtitles?format="

    asr_json = workdir / "asr.json"
    vad_json = workdir / "vad.json"
    clean_json = workdir / "asr-clean.json"
    cues_json = workdir / "cues.json"
    trans_json = workdir / "translation.json"
    srt_path = workdir / "bilingual.srt"
    vtt_path = workdir / "bilingual.vtt"
    target_srt = workdir / f"{args.target}.srt"
    target_vtt = workdir / f"{args.target}.vtt"
    result_path = (args.output or workdir / "result.json").expanduser().resolve()
    log_path = workdir / "pipeline.log"

    log_fp = log_path.open("w", encoding="utf-8")

    def log_banner(text: str) -> None:
        log_fp.write(f"\n===== {text} =====\n")
        log_fp.flush()
        print(f"===== {text} =====", file=sys.stderr, flush=True)

    # ---------------- 解释器与依赖 ----------------
    py_whisper = venv_python(WHISPER_VENV)
    py_qwen = None
    use_qwen = subtitles_path is None and args.source in {"auto", "zh", "yue", "en", "ja", "ko"}
    if subtitles_path is None and not check_module(py_whisper, "faster_whisper"):
        fail(E_MODEL_UNAVAILABLE, "PREPARE", f"{WHISPER_VENV} 里没有 faster_whisper，VAD 无法执行")
    if args.target != args.source and not check_module(py_whisper, "requests"):
        fail(E_MODEL_UNAVAILABLE, "PREPARE", f"{WHISPER_VENV} 里没有 requests，翻译无法执行")

    if not use_qwen and subtitles_path is None and not args.model.exists():
        fail(E_MODEL_UNAVAILABLE, "PREPARE", f"Whisper 模型目录不存在：{args.model}")

    if use_qwen:
        py_qwen = venv_python(QWEN_ASR_VENV)
        if not check_module(py_qwen, "torch"):
            fail(
                E_MODEL_UNAVAILABLE,
                "PREPARE",
                f"{QWEN_ASR_VENV} 里没有 torch，请先安装 CUDA 版 PyTorch",
            )
        if not check_module(py_qwen, "qwen_asr"):
            fail(
                E_MODEL_UNAVAILABLE,
                "PREPARE",
                f"{QWEN_ASR_VENV} 里没有 qwen_asr，无法执行 Qwen3-ASR",
            )
        if not args.qwen_asr_model.exists():
            fail(
                E_MODEL_UNAVAILABLE,
                "PREPARE",
                f"Qwen3-ASR 模型目录不存在：{args.qwen_asr_model}",
            )
        if not args.qwen_aligner_model.exists():
            fail(
                E_MODEL_UNAVAILABLE,
                "PREPARE",
                f"Qwen3-ForcedAligner 模型目录不存在：{args.qwen_aligner_model}",
            )

    if args.target != args.source and not ollama_reachable(args.ollama):
        fail(
            E_MODEL_UNAVAILABLE,
            "PREPARE",
            f"Ollama 没有响应（{args.ollama}）。请先启动 Ollama 并确认 qwen3.5:9b 已就绪",
        )

    emit_progress("PREPARE", 5, "输入校验通过")

    stages: list[dict[str, object]] = []

    def record(stage: str, seconds: float) -> None:
        stages.append({"stage": stage, "elapsedSeconds": round(seconds, 3)})

    max_chunk = args.max_chunk_seconds or MAX_CHUNK_SECONDS.get(args.source, DEFAULT_MAX_CHUNK_SECONDS)
    asr_started = time.monotonic()
    if subtitles_path is not None:
        log_banner(f"1/6 导入已有字幕 {subtitles_path.name}")
        emit_progress("ASR", 10, "读取 SRT")
        import_cmd = [
            str(py_whisper), "-u", str(SCRIPT_DIR / "import_srt.py"), str(subtitles_path),
            "--source", args.source,
            "--input", str(input_path),
            "--output", str(asr_json),
        ]
        try:
            run_step(import_cmd, "IMPORT_SUBTITLES", log_fp, timeout=120)
        except (RuntimeError, StepTimeout) as exc:
            fail(E_INVALID_PARAM, "PREPARE", f"导入 SRT 失败：{exc}")

        asr_data = json.loads(asr_json.read_text(encoding="utf-8"))
        cues_data = asr_data
        cues_json.write_text(
            json.dumps(cues_data, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
        duration = float(asr_data.get("duration") or 0)
        effective_source = args.source
        record("IMPORT_SUBTITLES", time.monotonic() - asr_started)
        emit_progress("ASR", 70, f"导入 {asr_data.get('segmentCount', 0)} 条")
    else:
        # ---------------- 1. ASR ----------------
        if use_qwen:
            emit_progress("ASR", 5, "释放翻译模型显存")
            unload_ollama_model(args.ollama)
            vad_cmd = [
                str(py_whisper), "-u", str(SCRIPT_DIR / "vad_route_asr.py"), str(input_path),
                "--source", args.source,
                "--max-chunk-seconds", str(max_chunk),
                "--overlap-seconds", "1",
                "--vad-only",
                "--output", str(vad_json),
            ]
            if args.ffmpeg:
                vad_cmd += ["--ffmpeg", args.ffmpeg]

            log_banner(f"1/6 VAD  source={args.source} maxChunk={max_chunk}s")
            emit_progress("ASR", 6, "抽音频 / VAD")
            try:
                run_step(
                    vad_cmd,
                    "VAD",
                    log_fp,
                    timeout=max(600.0, args.timeout_scale * 900),
                )
            except StepTimeout as exc:
                fail(E_WORKER_TIMEOUT, "VAD", str(exc))
            except StepError as exc:
                fail(
                    E_MEDIA_ERROR,
                    "VAD",
                    f"VAD 预处理失败：{' | '.join(exc.tail[-3:])}",
                )

            asr_cmd = [
                str(py_qwen), "-u", str(SCRIPT_DIR / "qwen_route_asr.py"), str(input_path),
                "--source", args.source,
                "--asr-model", str(args.qwen_asr_model),
                "--aligner-model", str(args.qwen_aligner_model),
                "--device", args.device,
                "--vad-json", str(vad_json),
                "--max-chunk-seconds", str(max_chunk),
                "--overlap-seconds", "1",
                "--output", str(asr_json),
            ]
        else:
            asr_cmd = [
                str(py_whisper), "-u", str(SCRIPT_DIR / "vad_route_asr.py"), str(input_path),
                "--source", args.source,
                "--model", str(args.model),
                "--device", args.device,
                "--compute-type", args.compute_type,
                "--max-chunk-seconds", str(max_chunk),
                "--overlap-seconds", "1",
                "--output", str(asr_json),
            ]
        if not use_qwen and args.glossary:
            asr_cmd += ["--glossary", str(args.glossary)]
        if args.ffmpeg:
            asr_cmd += ["--ffmpeg", args.ffmpeg]

        chunk_pattern = re.compile(r"chunk (\d+)/(\d+)")
        inner_pattern = re.compile(r"asr-progress (\d+)")
        asr_state = {"done": 0, "total": 1, "inner": 0.0}

        def asr_progress(line: str) -> None:
            m = chunk_pattern.search(line)
            inner = inner_pattern.search(line)
            if m:
                asr_state["done"] = int(m.group(1))
                asr_state["total"] = max(1, int(m.group(2)))
                asr_state["inner"] = 0.0
                finished = asr_state["done"] / asr_state["total"]
            elif inner:
                asr_state["inner"] = int(inner.group(1)) / 100.0
                finished = (asr_state["done"] + asr_state["inner"]) / asr_state["total"]
            else:
                return
            emit_progress(
                "ASR",
                min(65.0, 15 + 50.0 * max(0.0, finished)),
                f"chunk {asr_state['done']}/{asr_state['total']}",
            )

        log_banner(f"1/6 ASR  source={args.source} maxChunk={max_chunk}s device={args.device}")
        emit_progress("ASR", 8, "抽音频 / VAD")
        try:
            run_step(asr_cmd, "ASR", log_fp, asr_progress, timeout=args.timeout_scale * 3600)
        except StepTimeout as exc:
            fail(E_WORKER_TIMEOUT, "ASR", str(exc))
        except StepError as exc:
            blob = " ".join(exc.tail).lower()
            if any(k in blob for k in ("cublas", "cudnn", "no kernel image", "cuda driver", "cuda is not")):
                fail(
                    E_MODEL_UNAVAILABLE,
                    "ASR",
                    "GPU 推理库加载失败（缺 cuBLAS/CuDNN，或这台机器没有可用显卡）。"
                    "不传 --device 时流水线会自动选 CPU，直接重试即可",
                )
            if any(
                k in blob
                for k in (
                    "invalid data found",
                    "moov atom not found",
                    "could not find codec",
                    "error opening input",
                    "no such file or directory",
                    "does not contain any stream",
                )
            ):
                fail(E_MEDIA_ERROR, "ASR", "视频无法解析：文件可能损坏，或没有音轨")
            fail(E_ASR_FAILED, "ASR", f"{exc}；末尾输出：{' | '.join(exc.tail[-3:])}")

        if not asr_json.exists():
            fail(E_ASR_FAILED, "ASR", "ASR 没有产出 asr.json")

        asr_data = json.loads(asr_json.read_text(encoding="utf-8"))
        duration = float(asr_data.get("duration") or 0)
        detected = asr_data.get("detectedLanguage")
        effective_source = detected if args.source == "auto" and detected else args.source
        record("ASR", time.monotonic() - asr_started)
        emit_progress("ASR", 70, f"{asr_data.get('segmentCount', 0)} 段")

        # ---------------- 2. 幻觉句清洗 ----------------
        log_banner("2/6 清洗幻觉句")
        emit_progress("CLEAN", 71, "剔除固定幻觉句")
        clean_started = time.monotonic()
        clean_cmd = [str(py_whisper), "-u", str(SCRIPT_DIR / "postprocess_asr.py"), str(asr_json),
                     "--output", str(clean_json)]
        try:
            run_step(clean_cmd, "CLEAN", log_fp, timeout=600)
        except (RuntimeError, StepTimeout) as exc:
            fail(E_ASR_FAILED, "CLEAN", f"后处理失败：{exc}")
        record("CLEAN", time.monotonic() - clean_started)
        emit_progress("CLEAN", 73)

        # ---------------- 3. 切字幕句 ----------------
        log_banner("3/6 切分字幕句")
        emit_progress("CUE", 74, "按词级时间戳切短句")
        cue_started = time.monotonic()
        cue_cmd = [str(py_whisper), "-u", str(SCRIPT_DIR / "split_subtitle_cues.py"), str(clean_json),
                   "--language", effective_source if effective_source in {"en", "ja", "zh", "yue", "ko"} else "en",
                   "--output", str(cues_json)]
        # 有 VAD 语音段就用它给字幕画硬边界：字幕不许跨过静音。
        # 这能修掉"字幕比语音晚消失""虚词被标到静音里"这两类错位。
        if vad_json.exists():
            cue_cmd += ["--vad", str(vad_json)]
        try:
            run_step(cue_cmd, "CUE", log_fp, timeout=600)
        except (RuntimeError, StepTimeout) as exc:
            fail(E_ASR_FAILED, "CUE", f"切句失败：{exc}")
        record("CUE", time.monotonic() - cue_started)
        emit_progress("CUE", 76)
        cues_data = json.loads(cues_json.read_text(encoding="utf-8"))

    cue_count = int(cues_data.get("segmentCount") or len(cues_data.get("segments", [])))
    if cue_count == 0:
        message = (
            "导入的 SRT 没有有效字幕内容"
            if subtitles_path is not None
            else "没有识别出任何语音内容，请确认视频里有人声且语言选择正确"
        )
        fail(E_ASR_FAILED, "CUE", message)

    terms_json = workdir / "terminology.json"
    terminology_data: dict[str, object] = {
        "theme": "",
        "terms": [],
        "degraded": True,
        "error": "terminology stage was not run",
    }
    if effective_source != args.target:
        log_banner(f"4/6 提取主题与术语 {effective_source} -> {args.target}")
        emit_progress("TERMS", 77, f"{cue_count} 条")
        terms_started = time.monotonic()
        terms_cmd = [
            str(py_whisper), "-u", str(SCRIPT_DIR / "summarize_terms.py"), str(cues_json),
            "--source", effective_source,
            "--target", args.target,
            "--ollama", args.ollama,
            "--output", str(terms_json),
        ]
        if args.glossary:
            terms_cmd += ["--glossary", str(args.glossary)]
        try:
            run_step(terms_cmd, "TERMS", log_fp, timeout=900)
            terminology_data = json.loads(terms_json.read_text(encoding="utf-8"))
        except (OSError, ValueError, RuntimeError, StepTimeout) as exc:
            # Terminology extraction is an enhancement. A model formatting error
            # should not discard otherwise valid subtitles.
            print(f"[warn] terminology extraction skipped: {exc}", file=sys.stderr, flush=True)
        record("TERMS", time.monotonic() - terms_started)
        emit_progress("TERMS", 82)

    # ---------------- 5. 翻译 ----------------
    if effective_source == args.target:
        # 同语言不需要翻译，直接复制，省掉两三分钟
        log_banner("5/6 翻译（源语言等于目标语言，跳过）")
        trans_data = {
            "model": None,
            "sourceLanguage": effective_source,
            "targetLanguages": [args.target],
            "segmentCount": cue_count,
            "successCount": cue_count,
            "segments": [
                {**seg, "source": seg.get("text", ""), args.target: seg.get("text", "")}
                for seg in cues_data["segments"]
            ],
        }
        trans_json.write_text(json.dumps(trans_data, ensure_ascii=False, indent=2), encoding="utf-8")
        record("TRANSLATE", 0.0)
        emit_progress("TRANSLATE", 96, "跳过")
    else:
        log_banner(f"5/6 翻译 {effective_source} -> {args.target}")
        emit_progress("TRANSLATE", 82, f"{cue_count} 条")
        translate_started = time.monotonic()
        translate_cmd = [
            str(py_whisper), "-u", str(SCRIPT_DIR / "ollama_translate_subtitles.py"), str(cues_json),
            "--source", effective_source,
            "--targets", args.target,
            "--batch-size", str(args.batch_size),
            "--ollama", args.ollama,
            "--output", str(trans_json),
        ]
        if args.glossary:
            translate_cmd += ["--glossary", str(args.glossary)]
        if terms_json.exists():
            translate_cmd += ["--terminology", str(terms_json)]

        batch_pattern = re.compile(r"translating (\d+)-(\d+)/(\d+)")

        def translate_progress(line: str) -> None:
            m = batch_pattern.search(line)
            if m:
                done, total = int(m.group(2)), int(m.group(3))
                emit_progress("TRANSLATE", 82 + 13.0 * done / max(1, total), f"{done}/{total} 条")

        try:
            run_step(translate_cmd, "TRANSLATE", log_fp, translate_progress,
                     timeout=args.timeout_scale * 3600)
        except StepTimeout as exc:
            fail(E_WORKER_TIMEOUT, "TRANSLATE", str(exc))
        except StepError as exc:
            blob = " ".join(exc.tail).lower()
            if any(k in blob for k in ("connection refused", "max retries", "newconnectionerror", "timed out")):
                fail(
                    E_MODEL_UNAVAILABLE,
                    "TRANSLATE",
                    "Ollama 连接失败或超时：请确认 ollama serve 在运行，且 qwen3.5:9b 已就绪",
                )
            fail(E_TRANSLATE_FAILED, "TRANSLATE", f"{exc}；末尾输出：{' | '.join(exc.tail[-3:])}")
        finally:
            unload_ollama_model(args.ollama)
        record("TRANSLATE", time.monotonic() - translate_started)
        emit_progress("TRANSLATE", 96)

    trans_data = json.loads(trans_json.read_text(encoding="utf-8"))

    # ---------------- 6. 导出字幕 ----------------
    log_banner("6/6 导出 SRT / VTT")
    emit_progress("EXPORT", 97, "写字幕文件")
    export_started = time.monotonic()
    export_cmd = [
        str(py_whisper), "-u", str(SCRIPT_DIR / "export_bilingual_srt.py"), str(trans_json),
        "--source-lang", effective_source,
        "--target-lang", args.target,
        "--output", str(srt_path),
        "--vtt-output", str(vtt_path),
        "--target-only-output", str(target_srt),
        "--target-only-vtt-output", str(target_vtt),
    ]
    try:
        run_step(export_cmd, "EXPORT", log_fp, timeout=600)
    except (RuntimeError, StepTimeout) as exc:
        fail(E_TRANSLATE_FAILED, "EXPORT", f"导出字幕失败：{exc}")
    record("EXPORT", time.monotonic() - export_started)

    # ---------------- 汇总 ----------------
    subtitles = []
    for index, seg in enumerate(trans_data.get("segments", []), start=1):
        source_text = str(seg.get("source", ""))
        translated_text = str(seg.get(args.target, ""))
        subtitles.append({
            "id": index,
            "startMs": int(round(float(seg["start"]) * 1000)),
            "endMs": int(round(float(seg["end"]) * 1000)),
            "sourceText": source_text,
            "translatedText": translated_text,
            "sourceLines": wrap_text(source_text, effective_source),
            "translatedLines": wrap_text(translated_text, args.target),
        })

    result = {
        # --- 与前端契约 result 结构对齐的字段 ---
        "durationMs": int(round(duration * 1000)),
        "sourceLang": effective_source,
        "targetLang": args.target,
        "subtitleCount": len(subtitles),
        "subtitles": subtitles,
        "downloads": {
            "srt": download_base + "srt",
            "vtt": download_base + "vtt",
            "json": download_base + "json",
        },
        # --- 给后端和面试演示看的诊断信息 ---
        "meta": {
            "input": str(input_path),
            "elapsedSeconds": round(time.monotonic() - total_started, 3),
            "stages": stages,
            "asr": {
                "model": asr_data.get("model"),
                "device": asr_data.get("device"),
                "durationSeconds": round(duration, 3),
                "rtf": asr_data.get("rtf"),
                "chunkCount": (asr_data.get("vad") or {}).get("chunkCount"),
                "maxChunkSeconds": max_chunk,
                "segmentCount": asr_data.get("segmentCount"),
                "lowConfidenceRemoved": (asr_data.get("filtering") or {}).get("lowConfidenceRemoved"),
                "deduplicatedSegments": (asr_data.get("filtering") or {}).get("deduplicatedSegments"),
            },
            "translation": {
                "model": trans_data.get("model"),
                "promptVersion": trans_data.get("promptVersion"),
                "segmentCount": trans_data.get("segmentCount"),
                "successCount": trans_data.get("successCount"),
                "attempts": trans_data.get("attempts"),
            },
            "terminology": {
                "theme": terminology_data.get("theme"),
                "termCount": len(terminology_data.get("terms") or []),
                "degraded": terminology_data.get("degraded"),
            },
            "languageDetection": asr_data.get("languageDetection"),
            "asrCacheHit": asr_data.get("cacheHit"),
            "inputMode": "srt" if subtitles_path is not None else "asr",
            "workdir": str(workdir),
            "log": str(log_path),
        },
    }

    result_path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    log_fp.close()

    emit_progress("DONE", 100, f"{len(subtitles)} 条字幕")

    # 最后往 stdout 打一份摘要，Java 侧可以据此直接组响应
    print(
        json.dumps(
            {
                "ok": True,
                "subtitleCount": len(subtitles),
                "durationMs": result["durationMs"],
                "elapsedSeconds": result["meta"]["elapsedSeconds"],
                "outputs": result["downloads"],
                "result": str(result_path),
            },
            ensure_ascii=False,
        ),
        flush=True,
    )

    if args.clean:
        shutil.rmtree(workdir, ignore_errors=True)


def tempfile_mkdtemp() -> str:
    import tempfile
    return tempfile.mkdtemp(prefix="videomind-")


if __name__ == "__main__":
    main()
