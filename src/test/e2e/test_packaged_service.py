"""Exercise the actual Spring Boot JAR with synthetic media and an isolated Bot API."""
import hashlib
import http.client
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import closing
from pathlib import Path
from uuid import uuid4

from local_bot_api import LocalBotApi


FFMPEG = os.environ.get("FFMPEG_PATH", "ffmpeg")
FFPROBE = os.environ.get("FFPROBE_PATH", "ffprobe")


def make_video(file, size, *, mov=False):
    subprocess.run([FFMPEG, "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    f"testsrc=size={size}:rate=30000/1001:duration=1", "-c:v", "libx264",
                    "-threads", "1", "-pix_fmt", "yuv444p" if mov else "yuv420p",
                    "-f", "mov" if mov else "mp4", file], check=True, timeout=20)


def probe(file):
    raw = subprocess.check_output([FFPROBE, "-v", "error", "-show_format", "-show_streams",
                                   "-of", "json", file], timeout=15)
    return json.loads(raw)


def stop_app(app):
    if app.poll() is None:
        app.terminate()
        try:
            app.wait(timeout=15)
        except subprocess.TimeoutExpired:
            app.kill()
            app.wait(timeout=10)


class PackagedServiceCase(unittest.TestCase):
    def video_result(self, message, mode, copy=1, total=1):
        self.assertEqual(f"✨ <b>Видео · копия {copy}/{total}</b>\nРежим: {mode}", message["caption"])
        button = message["reply_markup"]["inline_keyboard"][0][0]
        self.assertIn("Сообщить результат публикации", button["text"])
        key = button["callback_data"].removeprefix("fb:")
        self.assertRegex(key, r"^[a-f0-9]{32}$")
        record = self.state / "feedback" / f"{key}.properties"
        return dict(line.split("=", 1) for line in record.read_text("ascii").splitlines()
                    if "=" in line and not line.startswith("#"))

    @classmethod
    def setUpClass(cls):
        directory = tempfile.TemporaryDirectory(prefix="vuniq-e2e-")
        cls.addClassCleanup(directory.cleanup)
        cls.state = Path(directory.name).resolve()
        media = cls.state / "bot-api"
        media.mkdir()
        tmp = cls.state / "tmp"
        tmp.mkdir()
        cls.bot = LocalBotApi({name: media / name for name in ("copy.mp4", "source.mp4", "photo.png",
                                                               "voice.ogg")}, tmp)
        cls.addClassCleanup(cls.bot.server_close)
        thread = threading.Thread(target=cls.bot.serve_forever, daemon=True)
        thread.start()
        cls.addClassCleanup(thread.join)
        cls.addClassCleanup(cls.bot.shutdown)
        cls.start_app()

    @classmethod
    def start_app(cls):
        tmp = cls.state / "tmp"
        media = cls.state / "bot-api"
        log = cls.state / "app.log"
        with log.open("wb") as output:
            app = subprocess.Popen([
                JAVA, f"-Djava.io.tmpdir={tmp}", "-jar", JAR, "--server.address=127.0.0.1", "--server.port=0",
                "--spring.servlet.multipart.max-file-size=1MB", "--spring.servlet.multipart.max-request-size=2MB",
                "--telegram.enabled=true", "--telegram.token=999:TEST", "--telegram.allowed-chat-ids=",
                f"--telegram.offset-file={cls.state / 'offset'}", f"--telegram.local-api-files={media}",
                f"--telegram.local-api-port={cls.bot.server_port}", "--telegram.feedback-admin-ids=42,44",
                "--telegram.reference-enabled=true", "--telegram.feedback-uploads-enabled=false",
                "--telegram.high-chat-ids=50",
                "--telegram.creative-chat-ids=44,50",
            ], cwd=cls.state, stdout=output, stderr=subprocess.STDOUT)
        cls.app = app
        cls.addClassCleanup(stop_app, app)
        # Tomcat reports the port after binding it. No reserve/release race between test runs.
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline and app.poll() is None:
            port = re.search(rb"Tomcat started on port (\d+)", log.read_bytes())
            if port:
                cls.port = int(port[1])
                return
            time.sleep(0.1)
        raise RuntimeError("Test JAR failed to start:\n" + log.read_text(encoding="utf-8", errors="replace")[-2000:])


class PackagedServiceTest(PackagedServiceCase):
    def upload(self, data):
        boundary = uuid4().hex
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="sample.mov"\r\n'
                'Content-Type: video/quicktime\r\n\r\n').encode() + data + f'\r\n--{boundary}--\r\n'.encode()
        with closing(http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)) as client:
            client.request("POST", "/api/videos/unique", body,
                           {"Content-Type": f"multipart/form-data; boundary={boundary}"})
            response = client.getresponse()
            return response.status, response.headers, response.read()

    def test_quicktime_upload_returns_playable_mp4_with_matching_hashes(self):
        source = self.state / "odd.mov"
        make_video(source, "321x241", mov=True)
        original = probe(source)
        self.assertEqual("qt", original["format"]["tags"]["major_brand"].strip())
        stream = original["streams"][0]
        self.assertEqual((321, 241, "30000/1001"), (stream["width"], stream["height"], stream["r_frame_rate"]))

        data = source.read_bytes()
        status, headers, result = self.upload(data)
        self.assertEqual(200, status)
        self.assertEqual("video/mp4", headers.get_content_type())
        self.assertEqual(hashlib.sha256(data).hexdigest(), headers["X-Hash-Before"])
        self.assertEqual(hashlib.sha256(result).hexdigest(), headers["X-Hash-After"])

        output = self.state / "result.mp4"
        output.write_bytes(result)
        encoded = probe(output)
        self.assertIn("mp4", encoded["format"]["format_name"].split(","))
        self.assertNotEqual("qt", encoded["format"]["tags"]["major_brand"].strip())
        self.assertEqual(["video"], [s["codec_type"] for s in encoded["streams"]])
        video = encoded["streams"][0]
        self.assertEqual(("h264", "yuv420p"), (video["codec_name"], video["pix_fmt"]))
        self.assertEqual((0, 0), (video["width"] % 2, video["height"] % 2))
        subprocess.run([FFMPEG, "-nostdin", "-v", "error", "-xerror", "-i", output, "-f", "null", "-"],
                       check=True, timeout=20)

    def test_multipart_file_limit(self):
        limit = 1024 * 1024
        # At the limit, multipart accepts the file and media validation rejects the fake MOV.
        self.assertEqual(422, self.upload(bytes(limit))[0])
        self.assertEqual(413, self.upload(bytes(limit + 1))[0])

    def test_reference_pair_deletion_and_feedback_in_packaged_bot(self):
        bot = self.bot
        files = bot.media
        make_video(files["copy.mp4"], "96x160")
        make_video(files["source.mp4"], "112x160")
        subprocess.run([FFMPEG, "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=s=40x24",
                        "-frames:v", "1", "-threads", "1", files["photo.png"]], check=True, timeout=20)

        archive = self.state / "feedback-materials"
        bot.message(43, text="/reference")
        bot.wait_for("sendMessage", 43, "Команда /reference доступна администратору")
        self.assertFalse(archive.exists())
        bot.message(44, text="/reference")
        bot.wait_for("sendMessage", 44, "Пример другого сервиса")
        bot.message(42, text="/reference")
        bot.click(bot.wait_for("sendMessage", 42, "Пример другого сервиса"), "согласен")
        bot.click(bot.wait_for("sendMessage", 42, "Сначала приложите"), "Обработанная копия")
        bot.attach(bot.wait_for("sendMessage", 42, "Отправьте один файл"), "copy.mp4")
        bot.click(bot.wait_for("sendMessage", 42, "96 × 160"), "Исходник")
        bot.attach(bot.wait_for("sendMessage", 42, "Отправьте один файл"), "source.mp4")
        summary = bot.wait_for("sendMessage", 42, "112 × 160 → 96 × 160")
        self.assertCountEqual(["copy.bin", "source.bin"], [f.name for f in archive.rglob("*.bin")])
        bot.click(summary, "Удалить материалы")
        bot.wait_for("sendMessage", 42, "Материалы обращения удалены")
        self.assertEqual([], list(archive.rglob("*.bin")))

        bot.message(42, text="/feedback_stats")
        bot.wait_for("sendMessage", 42, "Выданных копий пока нет")
        photo = files["photo.png"]
        bot.message(42, document={"file_id": photo.name, "file_name": photo.name, "file_size": photo.stat().st_size})
        copy = bot.wait_for("sendDocument", 42)
        self.assertTrue(copy["document"].startswith(b"\xff\xd8\xff"), "Expected a JPEG document")
        bot.click(copy, "Сообщить результат публикации")
        vote = bot.wait_for("editMessageReplyMarkup", 42, message_id=copy["message_id"])
        bot.click(vote, "Ещё не проверял")
        saved = bot.wait_for("editMessageReplyMarkup", 42, message_id=copy["message_id"])
        rows = saved["reply_markup"]["inline_keyboard"]
        self.assertEqual(1, len(rows))
        self.assertIn("изменить", rows[0][0]["text"])

        bot.message(42, text="/feedback_stats")
        report = bot.wait_for("sendMessage", 42, "не проверяли 1")
        self.assertIn("Проверено 0", report["text"])
        bot.message(43, text="/feedback_stats")
        bot.wait_for("sendMessage", 43, "Команда доступна администратору")


class CreativePilotTest(PackagedServiceCase):
    def test_creative_preview_edit_confirm_and_single_export(self):
        bot = self.bot
        chat = 44
        bot.message(43, text="/creative")
        bot.wait_for("sendMessage", 43, "участникам пилота")
        bot.message(chat, text="/start")
        bot.click(bot.wait_for("sendMessage", chat, "студия копий"), "Creative")
        prompt = bot.wait_for("sendMessage", chat, "Отправьте свой MP4")
        source = bot.media["source.mp4"]
        speech = bot.media["voice.ogg"]
        subprocess.run([FFMPEG, "-y", "-v", "error", "-f", "lavfi", "-i",
                        "testsrc2=s=360x640:r=25:d=7", "-c:v", "libx264", source], check=True, timeout=20)
        subprocess.run([FFMPEG, "-y", "-v", "error", "-f", "lavfi", "-i",
                        "sine=frequency=900:duration=2", "-c:a", "libopus", speech], check=True, timeout=20)
        original, narration = source.read_bytes(), speech.read_bytes()
        bot.attach(prompt, source.name)
        first = bot.wait_for("sendMessage", chat, "весь ролик")
        bot.click(first, "Выбрать сцены")

        def reply(prompt, **fields):
            bot.message(chat, reply_to_message={"from": {"is_bot": True},
                        "message_id": prompt["message_id"], "text": prompt["text"]}, **fields)

        reply(bot.wait_for("sendMessage", chat, "Укажите сцены"), text="0-3,4-7")
        bot.click(bot.wait_for("sendMessage", chat, "0-3,4-7"), "Обратить порядок")
        bot.click(bot.wait_for("sendMessage", chat, "4-7,0-3"), "Титр")
        reply(bot.wait_for("sendMessage", chat, "текстом заголовка"), text="Урок <1> & свет")
        bot.click(bot.wait_for("sendMessage", chat, "Урок &lt;1&gt; &amp; свет"), "Озвучка")
        reply(bot.wait_for("sendMessage", chat, "голосовое сообщение"),
              voice={"file_id": speech.name, "file_size": len(narration)})
        draft = bot.wait_for("sendMessage", chat, "голос и тихий фон")
        bot.click(first, "Предпросмотр")
        bot.wait_for("sendMessage", chat, "Черновик изменён")
        bot.click(draft, "Предпросмотр")
        preview = bot.wait_for("sendVideo", chat)
        self.assertIn("Предпросмотр Creative", preview["caption"])
        file = self.state / "creative.mp4"
        file.write_bytes(preview["video"])
        self.assertEqual(480, probe(file)["streams"][0]["height"])
        bot.wait_for("editMessageText", chat, "Предпросмотр готов")
        bot.message(chat, text="/feedback_stats")
        bot.wait_for("sendMessage", chat, "Выданных копий пока нет")
        bot.click(preview, "Изменить")
        edit = bot.wait_for("sendMessage", chat, "голос и тихий фон")
        bot.click(preview, "Получить MP4")
        bot.wait_for("sendMessage", chat, "Черновик изменён")
        bot.click(edit, "Только голос")
        # Local Bot API getFile re-fetches a consumed file by its stable Telegram file_id.
        source.write_bytes(original)
        speech.write_bytes(narration)
        bot.click(bot.wait_for("sendMessage", chat, "только голос"), "Предпросмотр")
        ready = bot.wait_for("sendVideo", chat)
        bot.wait_for("editMessageText", chat, "Предпросмотр готов")
        source.write_bytes(original)
        speech.write_bytes(narration)
        bot.click(ready, "Получить MP4")
        final = bot.wait_for("sendVideo", chat)
        row = self.video_result(final, "🎞 Creative")
        self.assertNotIn("originalVolume", row)
        file.write_bytes(final["video"])
        info = probe(file)
        self.assertEqual(640, info["streams"][0]["height"])
        self.assertTrue(any(stream["codec_name"] == "aac" for stream in info["streams"]))
        self.assertAlmostEqual(6, float(info["format"]["duration"]), delta=.1)
        self.assertIn("1 исходников и 1 копий", bot.wait_for("sendMessage", chat, "Все копии отправлены")["text"])
        bot.click(ready, "Получить MP4")
        bot.wait_for("sendMessage", chat, "Черновик изменён")
        bot.message(chat, text="/feedback_stats")
        report = bot.wait_for("sendMessage", chat, "creative · video-v3 · монтаж")
        self.assertIn("Выдано 1,", report["text"])


class RepeatVideoTest(PackagedServiceCase):
    def test_same_bytes_new_upload_and_restart(self):
        bot = self.bot
        chat = 44

        def upload(original, name, mode, caption=""):
            source = bot.media[name]
            source.write_bytes(original)
            bot.message(chat, caption=caption, document={
                "file_id": name, "file_name": name, "file_size": len(original)})
            msg = bot.wait_for("sendVideo", chat)
            bot.wait_for("sendMessage", chat, "Все копии отправлены")
            row = self.video_result(msg, mode)
            output = self.state / "repeat.mp4"
            output.write_bytes(msg["video"])
            duration = float(probe(output)["format"]["duration"])
            self.assertAlmostEqual(6 / float(row["speed"]), duration, delta=.14)

            def decoded(*args):
                data = subprocess.check_output([FFMPEG, "-nostdin", "-v", "error", "-i", output,
                                                *args, "-"], timeout=20)
                self.assertTrue(data)
                return hashlib.sha256(data).digest()

            return (row, hashlib.sha256(msg["video"]).digest(),
                    decoded("-an", "-frames:v", "1", "-pix_fmt", "gray", "-f", "rawvideo"),
                    decoded("-vn", "-f", "s16le"))

        for mode, tone in [("Basic", 440), ("🔥 Hard", 660)]:
            bot.message(chat, text="/settings")
            bot.click(bot.wait_for("sendMessage", chat, "Настройки обработки"), mode.split()[-1])
            bot.wait_for("editMessageText", chat, "Настройки обработки")
            source = bot.media["source.mp4"]
            subprocess.run([FFMPEG, "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                            "testsrc2=s=240x320:r=25:d=6", "-f", "lavfi", "-i", f"sine=f={tone}:d=6",
                            "-c:v", "libx264", "-c:a", "aac", source], check=True, timeout=20)
            original = source.read_bytes()
            first = upload(original, "source.mp4", mode)
            self.assertEqual("1.01" if mode == "Basic" else "1.04", first[0]["speed"])
            if mode == "Basic":
                stop_app(self.app)
                self.start_app()
            second = upload(original, "copy.mp4", mode)
            self.assertNotEqual(first[0]["speed"], second[0]["speed"])
            self.assertNotEqual(first[0]["effectiveScale"], second[0]["effectiveScale"])
            for i in range(1, 4):
                self.assertNotEqual(first[i], second[i])
            third = upload(original, "source.mp4", mode, "speed=1.2 scale=0.9")
            self.assertEqual(("1.2", "0.9"), (third[0]["speed"], third[0]["scale"]))
            self.assertEqual(3, len({first[1], second[1], third[1]}))


class MirrorVideoTest(PackagedServiceCase):
    def test_outside_pilot_keeps_video_v2_even_for_feedback_admin(self):
        bot = self.bot
        chat = 42
        bot.message(chat, text="/start")
        home = bot.wait_for("sendMessage", chat, "студия копий")
        self.assertNotIn("Creative", str(home["reply_markup"]))
        bot.message(chat, text="/help")
        self.assertNotIn("cut=", bot.wait_for("sendMessage", chat, "Как это работает")["text"])
        source = bot.media["source.mp4"]
        subprocess.run([FFMPEG, "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                        "testsrc2=s=160x96:r=25:d=2", "-c:v", "libx264", source],
                       check=True, timeout=20)
        document = {"file_id": source.name, "file_name": source.name, "file_size": source.stat().st_size}
        bot.message(chat, caption="cut=0-1", document=document)
        bot.wait_for("sendMessage", chat, "только участникам пилота")
        bot.message(chat, document=document)
        result = bot.wait_for("sendVideo", chat)
        self.assertEqual("video-v2", self.video_result(result, "Basic")["version"])
        self.assertFalse((self.state / "video-history" / f"{chat}.properties").exists())
        bot.wait_for("sendMessage", chat, "Все копии отправлены")
        bot.message(chat, text="/feedback_stats")
        bot.wait_for("sendMessage", chat, "video-v2")

    def test_timeline_selection_and_feedback_group(self):
        bot = self.bot
        chat = 44
        source = bot.media["source.mp4"]
        for caption in ("cut=0-18", "speed=1 cut=8-12,0-4"):
            subprocess.run([FFMPEG, "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                            "testsrc2=s=160x96:r=25:d=12", "-c:v", "libx264", source],
                           check=True, timeout=20)
            bot.message(chat, caption=caption, document={
                "file_id": source.name, "file_name": source.name, "file_size": source.stat().st_size})
            if caption == "cut=0-18":
                bot.wait_for("sendMessage", chat, "выходит за конец видео")
                continue
            result = bot.wait_for("sendVideo", chat)
            row = self.video_result(result, "Basic")
            self.assertEqual("true", row["edited"])
            self.assertEqual("FULL", row["coverage"])
            self.assertEqual("32", row["frames"])
            output = self.state / "cut.mp4"
            output.write_bytes(result["video"])
            self.assertAlmostEqual(8, float(probe(output)["format"]["duration"]), delta=.1)
            bot.wait_for("sendMessage", chat, "Все копии отправлены")
            bot.message(chat, text="/feedback_stats")
            bot.wait_for("sendMessage", chat, "video-v3 · монтаж")

    def test_horizontal_mirror_on_every_video_copy(self):
        chat = 50
        bot = self.bot
        source = bot.media["source.mp4"]
        bot.message(chat, text="/settings")
        menu = bot.wait_for("sendMessage", chat, "Настройки обработки")

        def select(label):
            bot.click(menu, label)
            return bot.wait_for("editMessageText", chat, "Настройки обработки")

        was_mirrored = False
        for mode, mirror, audio in [("Basic", False, True), ("Basic", True, False),
                                    ("Hard", True, True), ("Hard", False, False)]:
            with self.subTest(mode=mode, mirror=mirror, audio=audio):
                menu = select(mode)
                rows = menu["reply_markup"]["inline_keyboard"]
                toggle = next(b for row in rows for b in row if "Отразить по горизонтали" in b["text"])
                self.assertEqual("mirror:off" if was_mirrored else "mirror:on", toggle["callback_data"])
                if was_mirrored != mirror:
                    menu = select("Отразить по горизонтали")
                    was_mirrored = mirror
                command = [FFMPEG, "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                           "color=black:s=128x96:r=25:d=2,drawbox=x=16:y=0:w=40:h=96:c=white:t=fill"]
                if audio:
                    command += ["-f", "lavfi", "-i", "sine=duration=2", "-c:a", "aac"]
                subprocess.run(command + ["-c:v", "libx264", source], check=True, timeout=20)
                bot.message(chat, caption="speed=1.25 scale=0.75", document={
                    "file_id": source.name, "file_name": source.name, "file_size": source.stat().st_size})
                for index in range(1, 4):
                    copy = bot.wait_for("sendVideo", chat)
                    row = self.video_result(copy, "🔥 Hard" if mode == "Hard" else mode, index, 3)
                    self.assertEqual("video-v3", row["version"])
                    self.assertIn("originalFrames", row)
                    self.assertEqual(index > 1, "previousCopyFrames" in row)
                    output = self.state / "check.mp4"
                    output.write_bytes(copy["video"])
                    info = probe(output)
                    self.assertEqual(audio, any(s["codec_name"] == "aac" for s in info["streams"]))
                    self.assertAlmostEqual(1.6, float(info["format"]["duration"]), delta=0.14)
                    # Average luminance of each half and of the top edge after scaling/padding.
                    frame = subprocess.check_output([FFMPEG, "-v", "error", "-i", output,
                        "-frames:v", "1", "-vf", "scale=2:16:flags=area", "-pix_fmt", "gray",
                        "-f", "rawvideo", "-"], timeout=15)
                    left, right = frame[16:18]
                    self.assertGreater(right - left if mirror else left - right, 50)
                    self.assertLess(max(frame[:2]), 25)
                bot.wait_for("sendMessage", chat, "Все копии отправлены")

        # Hard is still active. A partial override must keep the other Hard default.
        for caption, speed, scale in [("scale=0.94", "1.04", 0.94), ("speed=1.2", "1.2", 0.94)]:
            # The local Bot API file is consumed by the previous job.
            subprocess.run([FFMPEG, "-nostdin", "-y", "-v", "error", "-f", "lavfi", "-i",
                            "testsrc2=s=180x320:r=25:d=2", "-c:v", "libx264", source],
                           check=True, timeout=20)
            bot.message(chat, caption=caption, document={
                "file_id": source.name, "file_name": source.name, "file_size": source.stat().st_size})
            for index in range(3):
                result = bot.wait_for("sendVideo", chat)
                row = self.video_result(result, "🔥 Hard", index + 1, 3)
                if index == 0:
                    self.assertEqual(speed, row["speed"])
                zoom = float(row["effectiveScale"])
                self.assertTrue(scale * 1.08 <= zoom <= scale * 1.14, zoom)
            bot.wait_for("sendMessage", chat, "Все копии отправлены")


if __name__ == "__main__":
    JAR = Path(sys.argv[1]).resolve(strict=True)
    JAVA = Path(sys.argv[2], "bin", "java.exe" if os.name == "nt" else "java").resolve(strict=True)
    unittest.main(argv=[sys.argv[0]], verbosity=2)
