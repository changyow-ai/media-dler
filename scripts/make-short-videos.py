import argparse
import subprocess
import tempfile
from pathlib import Path


def run(*args):
    subprocess.run(args, check=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--ffmpeg", default="ffmpeg")
    fixtures = parser.add_mutually_exclusive_group(required=True)
    fixtures.add_argument("--model-dir", type=Path)
    fixtures.add_argument("--cloud-resume", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as work:
        def speech(text, voice="Meijia"):
            audio = Path(work) / f"{text}.aiff"
            run("say", "-v", voice, "-o", audio, text)
            if audio.stat().st_size <= 4096:
                raise RuntimeError("Empty speech synthesis")
            return audio

        if args.cloud_resume:
            run(args.ffmpeg, "-v", "error", "-y",
                "-i", speech("Blue skies over the harbor.", "Samantha"),
                "-i", speech("Green apples in the basket.", "Samantha"),
                "-i", speech("Red lanterns on the bridge.", "Samantha"),
                "-f", "lavfi", "-i", "sine=frequency=880:duration=0.2",
                "-filter_complex", "[0]adelay=60000[a];[1]adelay=330000[b];[2]adelay=540000[c];"
                "[3]adelay=660000[d];[a][b][c][d]amix=inputs=4:normalize=0,apad",
                "-t", "720", "-ar", "16000", "-ac", "1", args.output / "cloud-resume.wav")
            return

        def clip(name, duration, tracks, rate=44100, channels=1, gain=1,
                 color="maroon", size="320x180", music=False):
            webm = name.endswith(".webm")
            command = [args.ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i",
                       f"color=c={color}:s={size}:r=12:d={duration}"]
            filters = []
            for i, (start, audio) in enumerate(tracks, 1):
                command.extend(["-i", audio])
                filters.append(f"[{i}:a]aresample=48000,adelay={start}:all=1,volume={gain}[a{i}]")
            if music:
                i = len(tracks) + 1
                notes = [262, 330, 392, 523, 392, 330, 294, 247]
                chord = "+".join(f"sin(2*PI*{n}*t)*between(mod(t,4),{j/2},{j/2+0.49})"
                                 for j, n in enumerate(notes))
                command.extend(["-f", "lavfi", "-i", f"aevalsrc='0.06*({chord})':d={duration}"])
                filters.append(f"[{i}:a]aresample=48000[a{i}]")
            if filters:
                count = len(filters)
                mix = "".join(f"[a{i}]" for i in range(1, count + 1))
                filters.append(f"{mix}amix=inputs={count}:normalize=0,apad[out]")
                command.extend(["-filter_complex", ";".join(filters), "-map", "0:v", "-map", "[out]",
                                "-ar", str(rate), "-ac", str(channels), "-c:a", "libopus" if webm else "aac"])
            elif name == "silence.mp4":
                command.extend(["-f", "lavfi", "-i", f"anullsrc=r={rate}:cl=mono", "-c:a", "aac"])
            run(*command, "-c:v", "libvpx" if webm else "libx264", "-t", str(duration), args.output / name)

        garden = [(0, "今天去公園散步。"), (5000, "花園裡有三朵玫瑰。"), (10000, "最後回家吃晚餐。")]
        ocean = [(0, "我們到了海邊。"), (5000, "沙灘上有一隻螃蟹。"), (10000, "傍晚坐火車回去。")]
        clip("garden.mp4", 15, [(t, speech(s)) for t, s in garden], color="green")
        clip("ocean.mp4", 15, [(t, speech(s)) for t, s in ocean], color="blue", size="240x180")
        clip("one.mp4", 1.75, [(0, speech("今天去公園。"))], rate=22050, channels=2)
        run(args.ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "color=c=purple:s=320x180:r=12:d=7",
            "-itsoffset", "5", "-i", args.output / "one.mp4", "-map", "0:v", "-map", "1:a",
            "-c:v", "libx264", "-c:a", "copy", args.output / "offset.mp4")
        clip("last.mp4", 9, [(7250, speech("今天去公園。"))], rate=48000)
        clip("first.mp4", 24, [(0, speech("謝謝大家。"))], rate=16000)
        clip("mixed.mp4", 8, [(0, speech("這次請先打開你的電腦。")),
                              (3100, speech("Open the browser and search for Python.", "Samantha"))])
        clip("silence.mp4", 2.5, [])
        clip("video-only.mp4", 3, [])
        lesson = [
            (0, "大家好，今天我們要介紹如何在家裡架設相簿。"),
            (5500, "第一步先準備一台電腦，確認硬碟還有多少空間。"),
            (11200, "如果照片太多，請考慮使用外接硬碟。"),
            (16500, "接下來我們要先設定一組密碼，再把照片分成不同的資料夾。"),
            (23500, "我們可以用年份來分類，也可以按照地點來整理。"),
            (29000, "舉例來說，去年秋天我們在京都拍了一百二十張照片。"),
            (36100, "整理好之後，隨時都可以用手機找到喜歡的照片。"),
            (41800, "有些圖片很大，上傳的時候可能需要等一下。"),
            (47500, "如果你打算分享給家人，也可以建立一個共用相簿。"),
            (53400, "最後一個步驟很重要。"),
            (57600, "記得定期備份你的照片，避免資料遺失。"),
            (63400, "今天的介紹就到這裡，謝謝大家。"),
        ]
        clip("window.mp4", 68, [(t, speech(s)) for t, s in lesson], rate=48000)
        recordings = args.model_dir / "test_wavs"
        zh, en = recordings / "zh.wav", recordings / "en.wav"
        clip("cropped.mp4", 2, [(0, zh)], rate=22050, channels=2)
        clip("clean.mp4", 6, [(0, zh)], rate=22050, channels=2)
        clip("quiet.mp4", 6, [(0, zh)], rate=22050, channels=2, gain=0.01)
        clip("music.mp4", 6, [(0, zh)], rate=22050, channels=2, gain=0.5, music=True)
        clip("english.webm", 8, [(0, en)], rate=48000)


if __name__ == "__main__":
    main()
