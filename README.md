# Lazy-Subx

แอป Live Subtitle สำหรับ Android ถอดเสียงจากสื่อภายในเครื่อง (Media Audio Playback Capture) แล้วแสดงซับไตเติลแบบหน้าต่างลอย โดยแยกการทำงานเป็น 3 ชั้น:

1. **ASR — Fun-voice Asr**: รับเสียง PCM 16 kHz mono แล้วแปลงเป็น WAV ก่อนส่ง HTTP POST แบบ `multipart/form-data` ไปยัง private OpenAI-compatible `/v1/audio/transcriptions` endpoint
2. **Translation — Gemini API**: รับข้อความจาก ASR พร้อมบริบทข้อความก่อนหน้า แล้วแปลด้วย Gemini `generateContent` (ค่าเริ่มต้น `gemini-3.5-flash-lite`)
3. **Display — Subtitle overlay**: แสดงข้อความต้นฉบับและคำแปล โดยเปิดโหมดสองภาษาได้จากการตั้งค่า

## ตั้งค่า ASR ส่วนตัว

ค่าเริ่มต้นของ ASR endpoint และ API key เป็นค่าว่างโดยตั้งใจ เพื่อให้ผู้ใช้กำหนด private server เองในหน้า API & Prompt:

- Name / Model: `Fun-voice Asr`
- Endpoint: URL ของเซิร์ฟเวอร์ที่รองรับ OpenAI-compatible transcription endpoint เช่น `https://your-server.example/v1/audio/transcriptions`
- API Key: เว้นว่างได้ถ้าเซิร์ฟเวอร์ไม่ต้องใช้ Bearer token

คำขอจะส่งฟิลด์ `file=audio.wav`, `model`, `response_format=json` และ `language` เมื่อเลือกภาษาต้นฉบับแบบระบุภาษาไว้ ผลลัพธ์ JSON ควรมีฟิลด์ `text`.

## ตั้งค่า Gemini

ใส่ Gemini API key จาก Google AI Studio ในหน้า API & Prompt ค่าเริ่มต้นของ key ว่างไว้ ไม่มีการฝังคีย์ไว้ในแอป ใช้ Gemini REST `generateContent` โดยส่งข้อความปัจจุบันและบริบทก่อนหน้า (สูงสุด 6 บรรทัด) เพื่อรักษาความต่อเนื่องของบทสนทนา

คำขอแปลถูกประมวลผลตามลำดับเพื่อป้องกันผลลัพธ์สลับลำดับ และมี retry แบบจำกัดสำหรับ HTTP 429, HTTP 5xx และข้อผิดพลาดเครือข่ายชั่วคราว

## Build

GitHub Actions workflow ใช้ JDK 17 และ Gradle 8.10.2:

```bash
gradle assembleDebug --stacktrace
```

ไฟล์ APK จะถูกอัปโหลดเป็น artifact ชื่อ `Lazy-Subx-debug-apk`.
