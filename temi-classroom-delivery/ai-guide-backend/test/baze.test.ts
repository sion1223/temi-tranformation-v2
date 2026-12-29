import assert from "node:assert/strict";
import test from "node:test";
import {
  BazeClient,
  BazeGeminiExplanationGenerator,
  BazeGeminiSpeechSynthesizer,
  SonioxGeminiVoiceRouter,
  SonioxSpeechTranscriber,
} from "../src/baze.js";

const BASE = "https://gateway.test/v1/gateway";
const noSleep = async () => {};

function fakeGateway(handlers: Record<string, (init: RequestInit | undefined) => Response>) {
  return new BazeClient("test-placeholder", BASE, async (input, init) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    assert.equal((init?.headers as Record<string, string>).Authorization, "Bearer test-placeholder");
    assert.ok(init?.signal);
    const key = `${method} ${url.slice(BASE.length)}`;
    const handler = handlers[key];
    if (!handler) throw new Error(`unexpected request ${key}`);
    return handler(init);
  });
}

function geminiJson(value: unknown) {
  return Response.json({ candidates: [{ content: { parts: [{ text: JSON.stringify(value) }] } }] });
}

test("Soniox transcriber submits WAV multipart and polls until completed", async () => {
  let polls = 0;
  const client = fakeGateway({
    "POST /audio/transcriptions/": init => {
      const form = init?.body as FormData;
      assert.equal(form.get("model"), "stt-async-v6");
      assert.deepEqual(form.getAll("language_hints"), ["ko", "en"]);
      assert.equal(form.get("enable_speaker_diarization"), "false");
      assert.ok(form.get("file") instanceof Blob);
      return Response.json({ operation_id: "soniox:abc", status: "processing" });
    },
    "GET /audio/transcriptions/soniox%3Aabc/": () => {
      polls += 1;
      return Response.json(polls < 2
        ? { operation_id: "soniox:abc", status: "processing" }
        : { operation_id: "soniox:abc", status: "completed", text: " 홈베이스로 가 " });
    },
  });
  const result = await new SonioxSpeechTranscriber(client, "stt-async-v6", 30_000, noSleep)
    .transcribe(new Uint8Array([1, 2, 3]), "audio/wav");
  assert.deepEqual(result, { text: "홈베이스로 가", model: "stt-async-v6" });
  assert.equal(polls, 2);
});

test("Soniox failure and empty transcript are reported as transcription errors", async () => {
  const failed = fakeGateway({
    "POST /audio/transcriptions/": () => Response.json({ operation_id: "op1" }),
    "GET /audio/transcriptions/op1/": () => Response.json({ status: "failed", error: "decode" }),
  });
  await assert.rejects(new SonioxSpeechTranscriber(failed, "stt-async-v6", 30_000, noSleep).transcribe(new Uint8Array([1]), "audio/wav"),
    { name: "SpeechTranscriptionError" });
  const empty = fakeGateway({
    "POST /audio/transcriptions/": () => Response.json({ operation_id: "op2" }),
    "GET /audio/transcriptions/op2/": () => Response.json({ status: "completed", text: "  " }),
  });
  await assert.rejects(new SonioxSpeechTranscriber(empty, "stt-async-v6", 30_000, noSleep).transcribe(new Uint8Array([1]), "audio/wav"),
    { name: "SpeechTranscriptionError" });
});

test("router sends the Soniox transcript to Gemini and keeps Soniox text as transcript", async () => {
  const transcriber = { transcribe: async () => ({ text: "볼륨 5로 설정해 줘", model: "stt-async-v6" }) };
  const client = fakeGateway({
    "POST /gemini/v1beta/models/gemini-3.8-flash:generateContent": init => {
      const body = JSON.parse(String(init?.body)) as {
        contents: Array<{ parts: Array<{ text: string }> }>;
        generationConfig: { responseMimeType: string; responseSchema: { required: string[] } };
      };
      assert.deepEqual(JSON.parse(body.contents[0]!.parts[0]!.text), { transcript: "볼륨 5로 설정해 줘" });
      assert.equal(body.generationConfig.responseMimeType, "application/json");
      assert.ok(body.generationConfig.responseSchema.required.includes("destination"));
      return geminiJson({ destination: "device_command", answer: "", deviceCommand: { action: "volume_set", level: 5 } });
    },
  });
  const route = await new SonioxGeminiVoiceRouter(transcriber, client, "gemini-3.8-flash").route(new Uint8Array([1]), "audio/wav");
  assert.deepEqual(route, {
    transcript: "볼륨 5로 설정해 줘",
    destination: "device_command",
    model: "stt-async-v6+gemini-3.8-flash",
    deviceCommand: { action: "volume_set", level: 5 },
  });
});

test("router returns Gemini answer for general conversation and rejects invalid destinations", async () => {
  const transcriber = { transcribe: async () => ({ text: "안녕", model: "stt-async-v6" }) };
  const ok = fakeGateway({
    "POST /gemini/v1beta/models/gemini-3.8-flash:generateContent": () =>
      geminiJson({ destination: "assistant", answer: "안녕하세요!", deviceCommand: null }),
  });
  const route = await new SonioxGeminiVoiceRouter(transcriber, ok, "gemini-3.8-flash").route(new Uint8Array([1]), "audio/wav");
  assert.equal(route.answer, "안녕하세요!");
  assert.equal(route.destination, "assistant");

  const bad = fakeGateway({
    "POST /gemini/v1beta/models/gemini-3.8-flash:generateContent": () =>
      geminiJson({ destination: "temi_builtin", answer: "", deviceCommand: null }),
  });
  await assert.rejects(new SonioxGeminiVoiceRouter(transcriber, bad, "gemini-3.8-flash").route(new Uint8Array([1]), "audio/wav"),
    { name: "VoiceRoutingError" });
});

test("Gemini explanation ignores thought parts and HTTP errors become upstream errors", async () => {
  const client = fakeGateway({
    "POST /gemini/v1beta/models/gemini-3.8-flash:generateContent": () => Response.json({
      candidates: [{ content: { parts: [{ text: "생각", thought: true }, { text: "가위는 조심히 사용하세요." }] } }],
    }),
  });
  const result = await new BazeGeminiExplanationGenerator(client, "gemini-3.8-flash").generate({ question: "가위", directoryMatches: [] });
  assert.deepEqual(result, { text: "가위는 조심히 사용하세요.", model: "gemini-3.8-flash", source: "gemini" });

  const failing = fakeGateway({
    "POST /gemini/v1beta/models/gemini-3.8-flash:generateContent": () => new Response("nope", { status: 403 }),
  });
  await assert.rejects(new BazeGeminiExplanationGenerator(failing, "gemini-3.8-flash").generate({ question: "가위", directoryMatches: [] }),
    { name: "UpstreamExplanationError" });
});

test("gateway TTS PCM is wrapped as a 24 kHz mono 16-bit WAV", async () => {
  const client = fakeGateway({
    "POST /audio/speech/": init => {
      assert.deepEqual(JSON.parse(String(init?.body)), { model: "gemini-3.1-flash-tts-preview", input: "안녕", voice: "Kore" });
      return new Response(new Uint8Array([1, 0, 2, 0]), { headers: { "Content-Type": "audio/pcm" } });
    },
  });
  const wav = Buffer.from(await new BazeGeminiSpeechSynthesizer(client).synthesize("안녕"));
  assert.equal(wav.toString("ascii", 0, 4), "RIFF");
  assert.equal(wav.toString("ascii", 8, 12), "WAVE");
  assert.equal(wav.readUInt32LE(24), 24_000);
  assert.equal(wav.readUInt16LE(22), 1);
  assert.equal(wav.readUInt16LE(34), 16);
  assert.equal(wav.readUInt32LE(40), 4);
  assert.deepEqual([...wav.subarray(44)], [1, 0, 2, 0]);
});
