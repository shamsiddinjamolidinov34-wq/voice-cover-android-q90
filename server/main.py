"""
VoiceCover AI - Backend API (FastAPI + Demucs + Seed-VC + ffmpeg)

Google Colab (T4 GPU) yoki mahalliy GPU serverda ishlaydi.
Android ilovadan kelgan:
1) `voice` (ovoz namunasi, 10-30 soniya toza ovoz)
2) `song` (cover qilinadigan qo'shiq)
fayllarini qabul qilib:
- Demucs bilan qo'shiqdan vokal va instrumentalni ajratadi
- Seed-VC (--f0-condition True) bilan vokalni sizning ovozingizga o'giradi
- ffmpeg bilan ton (pitch) va vokal balandligini moslab instrumentalga mikslaydi
"""

import os
import shutil
import subprocess
import threading
import uuid
from pathlib import Path
from typing import Dict, Optional

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse

app = FastAPI(title="VoiceCover AI Backend", version="2.0.0")

BASE_DIR = Path(os.environ.get("VOICECOVER_BASE_DIR", Path(__file__).parent))
JOBS_DIR = BASE_DIR / "jobs"
JOBS_DIR.mkdir(parents=True, exist_ok=True)

SEED_VC_DIR = Path(os.environ.get("SEED_VC_DIR", "/content/seed-vc"))
SEED_VC_DIFFUSION_STEPS = int(os.environ.get("SEED_VC_STEPS", "30"))

jobs: Dict[str, Dict[str, object]] = {}


def has_command(name: str) -> bool:
    return shutil.which(name) is not None


def has_seed_vc() -> bool:
    return (SEED_VC_DIR / "inference.py").exists()


def detect_engine() -> str:
    parts = []
    if has_command("demucs"):
        parts.append("demucs")
    if has_seed_vc():
        parts.append("seed-vc")
    if has_command("ffmpeg"):
        parts.append("ffmpeg")
    return "+".join(parts) if parts else "passthrough-demo"


def convert_to_wav(src: Path, dst: Path, sample_rate: int = 44100, mono: bool = False) -> Path:
    if not has_command("ffmpeg"):
        return src
    cmd = ["ffmpeg", "-y", "-i", str(src), "-ar", str(sample_rate)]
    if mono:
        cmd.extend(["-ac", "1"])
    cmd.append(str(dst))
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return dst


def run_seed_vc(source_vocal: Path, target_voice: Path, out_dir: Path) -> Path:
    out_dir.mkdir(parents=True, exist_ok=True)
    cmd = [
        "python3",
        str(SEED_VC_DIR / "inference.py"),
        "--source", str(source_vocal),
        "--target", str(target_voice),
        "--output", str(out_dir),
        "--diffusion-steps", str(SEED_VC_DIFFUSION_STEPS),
        "--length-adjust", "1.0",
        "--inference-cfg-rate", "0.7",
        "--f0-condition", "True",
        "--auto-f0-adjust", "False",
    ]
    subprocess.run(cmd, cwd=str(SEED_VC_DIR), check=True)
    wavs = sorted(out_dir.rglob("*.wav"), key=lambda p: p.stat().st_mtime, reverse=True)
    if not wavs:
        raise RuntimeError("Seed-VC natija .wav faylini yaratmadi")
    return wavs[0]


def process_cover_job(
    job_id: str,
    voice_path: Path,
    song_path: Path,
    pitch_shift: int,
    vocal_volume: float,
    output_path: Path,
) -> None:
    try:
        job_dir = JOBS_DIR / job_id
        jobs[job_id].update(
            status="processing",
            progress=10,
            stage="Audio fayllar WAV formatiga tayyorlanmoqda...",
        )

        voice_wav = convert_to_wav(voice_path, job_dir / "voice_ref.wav", sample_rate=44100, mono=True)
        song_wav = convert_to_wav(song_path, job_dir / "song_input.wav", sample_rate=44100, mono=False)

        vocals_path: Optional[Path] = None
        instrumental_path: Optional[Path] = None

        # 1) Demucs bilan vokal va instrumentalni ajratish
        if has_command("demucs"):
            jobs[job_id].update(progress=25, stage="Demucs bilan vokal va musiqa ajratilmoqda...")
            sep_out = job_dir / "separated"
            subprocess.run(
                ["demucs", "--two-stems=vocals", "-o", str(sep_out), str(song_wav)],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            found_vocals = list(sep_out.rglob("vocals.wav"))
            found_no_vocals = list(sep_out.rglob("no_vocals.wav"))
            if found_vocals and found_no_vocals:
                vocals_path = found_vocals[0]
                instrumental_path = found_no_vocals[0]

        # 2) Seed-VC bilan vokalni sizning ovozingizga klonlash (singing voice conversion)
        converted_vocal = vocals_path
        if vocals_path and has_seed_vc():
            jobs[job_id].update(progress=60, stage="Seed-VC bilan ovozingizga kaver qilinmoqda...")
            seed_out = job_dir / "seed_vc_out"
            converted_vocal = run_seed_vc(vocals_path, voice_wav, seed_out)
        elif has_seed_vc():
            jobs[job_id].update(progress=60, stage="Seed-VC bilan ovoz klonlanmoqda...")
            seed_out = job_dir / "seed_vc_out"
            converted_vocal = run_seed_vc(song_wav, voice_wav, seed_out)

        # 3) ffmpeg bilan pitch-shift va instrumentalga mikslash
        jobs[job_id].update(progress=88, stage="Vokal va instrumental mikslanmoqda...")
        if has_command("ffmpeg"):
            pitch_factor = 2 ** (pitch_shift / 12.0)
            if converted_vocal and instrumental_path:
                filter_complex = (
                    f"[0:a]asetrate=44100*{pitch_factor:.6f},aresample=44100,volume={vocal_volume:.2f}[v];"
                    f"[v][1:a]amix=inputs=2:duration=longest:dropout_transition=2:normalize=0[out]"
                )
                subprocess.run(
                    [
                        "ffmpeg", "-y",
                        "-i", str(converted_vocal),
                        "-i", str(instrumental_path),
                        "-filter_complex", filter_complex,
                        "-map", "[out]",
                        str(output_path),
                    ],
                    check=True,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
            else:
                target = converted_vocal if converted_vocal else song_wav
                af = f"asetrate=44100*{pitch_factor:.6f},aresample=44100,volume={vocal_volume:.2f}"
                subprocess.run(
                    ["ffmpeg", "-y", "-i", str(target), "-af", af, str(output_path)],
                    check=True,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
        else:
            shutil.copy2(converted_vocal or song_wav, output_path)

        jobs[job_id].update(
            status="completed",
            progress=100,
            stage="Tayyor!",
            result_url=f"/api/jobs/{job_id}/result",
        )
    except Exception as exc:
        jobs[job_id].update(status="failed", error=str(exc), stage="Xatolik yuz berdi")


@app.get("/health")
def health():
    return {"status": "ok", "engine": detect_engine()}


@app.post("/api/jobs")
async def create_job(
    voice: UploadFile = File(...),
    song: UploadFile = File(...),
    pitch_shift: int = Form(0),
    vocal_volume: float = Form(1.0),
):
    job_id = uuid.uuid4().hex[:10]
    job_dir = JOBS_DIR / job_id
    job_dir.mkdir(parents=True, exist_ok=True)

    safe_voice = Path(voice.filename or "ref.wav").name
    safe_song = Path(song.filename or "input.mp3").name
    voice_path = job_dir / f"voice_{safe_voice}"
    song_path = job_dir / f"song_{safe_song}"
    output_path = job_dir / "cover_result.wav"

    with voice_path.open("wb") as f:
        shutil.copyfileobj(voice.file, f)
    with song_path.open("wb") as f:
        shutil.copyfileobj(song.file, f)

    jobs[job_id] = {
        "job_id": job_id,
        "status": "queued",
        "progress": 5,
        "stage": "Navbatga qo'shildi...",
        "error": None,
        "result_url": None,
        "output_path": str(output_path),
    }

    worker = threading.Thread(
        target=process_cover_job,
        args=(job_id, voice_path, song_path, pitch_shift, vocal_volume, output_path),
        daemon=True,
    )
    worker.start()

    return {"job_id": job_id, "status": "queued", "message": "Jarayon boshlandi"}


@app.get("/api/jobs/{job_id}")
def get_job_status(job_id: str):
    job = jobs.get(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Job topilmadi")
    return {
        "job_id": job["job_id"],
        "status": job["status"],
        "progress": job["progress"],
        "stage": job["stage"],
        "error": job["error"],
        "result_url": job["result_url"],
    }


@app.get("/api/jobs/{job_id}/result")
def get_job_result(job_id: str):
    job = jobs.get(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Job topilmadi")
    if job["status"] != "completed":
        raise HTTPException(status_code=409, detail="Natija hali tayyor emas")
    output_path = Path(str(job["output_path"]))
    if not output_path.exists():
        raise HTTPException(status_code=404, detail="Natija fayli topilmadi")
    return FileResponse(str(output_path), media_type="audio/wav", filename=f"cover_{job_id}.wav")
