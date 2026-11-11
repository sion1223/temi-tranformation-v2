import assert from "node:assert/strict";
import test from "node:test";
import type { AddressInfo } from "node:net";
import { GeminiClient, GeminiVoiceRouter, GeminiSpeechTranscriber, GeminiExplanationGenerator, GeminiSpeechSynthesizer } from "../src/gemini.js";
import { createAppServer } from "../src/http-server.js";
import { GuideService } from "../src/guide-service.js";
import type { SupplyItemRepository } from "../src/supply-item-repository.js";

function clientFor(content: unknown[], inspect: (body: Record<string, unknown>) => void = () => {}) {
  return new GeminiClient("test-placeholder", async (url, options) => {
    assert.equal(url, "https://generativelanguage.googleapis.com/v1beta/interactions");
    const body = JSON.parse(String(options?.body)) as Record<string, unknown>;
    assert.equal(body.store, false);
    assert.equal(body.stream, false);
    assert.ok(options?.signal);
    inspect(body);
    return Response.json({ status: "completed", steps: [{ type: "model_output", content }] });
  });
}
function textClient(value: unknown, inspect?: (body: Record<string, unknown>) => void) {
  return clientFor([{ type: "text", text: JSON.stringify(value) }], inspect);
}
const route = { transcript: "홈베이스로 가", destination: "robot_command", answer: "" };

test("Gemini routes original WAV using a structured schema without invoking robot tools", async () => {
  const audio = new Uint8Array([1, 2, 3]);
  const router = new GeminiVoiceRouter(textClient(route, body => {
    assert.equal(body.model, "gemini-3.8-flash");
    assert.deepEqual(body.input, [{ type: "audio", mime_type: "audio/wav", data: "AQID" }]);
    // Interactions REST requires a text response format wrapping the JSON schema.
    const format = body.response_format as { type: string; mime_type: string; schema: { properties: { destination: unknown }; required: string[] } };
    assert.equal(format.type, "text");
    assert.equal(format.mime_type, "application/json");
    assert.ok(format.schema.required.includes("deviceCommand"));
    assert.deepEqual(format.schema.properties.destination,
      { type: "string", enum: ["robot_command", "device_command", "school_assistant", "assistant"] });
    assert.equal(body.tools, undefined);
  }));
  assert.deepEqual(await router.route(audio, "audio/wav"), { transcript: route.transcript, destination: "robot_command", model: "gemini-3.8-flash" });
  assert.equal((await new GeminiSpeechTranscriber(router).transcribe(audio, "audio/wav")).text, route.transcript);
});

test("Gemini general answer is returned as text for Gemini TTS", async () => {
  const router = new GeminiVoiceRouter(textClient({ transcript: "안녕", destination: "assistant", answer: "안녕하세요." }));
  assert.equal((await router.route(new Uint8Array([1]), "audio/wav")).answer, "안녕하세요.");
});

test("Gemini volume route carries only validated structured actions", async () => {
  for (const deviceCommand of [{ action: "volume_up", level: null }, { action: "volume_down", level: null },
    { action: "volume_set", level: 0 }, { action: "volume_set", level: 5 }, { action: "volume_set", level: 10 }]) {
    const result = await new GeminiVoiceRouter(textClient({ ...route, transcript: "음량 조절해", destination: "device_command", deviceCommand }))
      .route(new Uint8Array([1]), "audio/wav");
    assert.equal(result.destination, "device_command");
    assert.deepEqual(result.deviceCommand, deviceCommand);
    assert.equal(result.answer, undefined);
  }
});

test("Gemini rejects malformed out of range and mismatched device commands", async () => {
  const invalidCommands = [null, {}, { action: "play_music", level: null }, { action: "goTo", level: 5 },
    { action: "volume_up", level: 1 }, { action: "volume_down" }, { action: "volume_set", level: null },
    ...[-1, 11, 2.5, "5"].map(level => ({ action: "volume_set", level })),
    { action: "volume_set", level: 5, method: "goTo" }];
  for (const deviceCommand of invalidCommands) {
    await assert.rejects(new GeminiVoiceRouter(textClient({ ...route, destination: "device_command", deviceCommand }))
      .route(new Uint8Array([1]), "audio/wav"));
  }
  for (const destination of ["robot_command", "school_assistant", "assistant"]) {
    await assert.rejects(new GeminiVoiceRouter(textClient({ ...route, destination, answer: "설명입니다.",
      deviceCommand: { action: "volume_set", level: 5 } })).route(new Uint8Array([1]), "audio/wav"));
  }
});

test("routing rejects silence malformed classifications and missing answers", async () => {
  for (const invalid of [null, { ...route, transcript: "" }, { ...route, transcript: "x".repeat(301) },
    { ...route, destination: "goTo" }, { ...route, destination: "assistant", answer: "" }]) {
    await assert.rejects(new GeminiVoiceRouter(textClient(invalid)).route(new Uint8Array([1]), "audio/wav"));
  }
  await assert.rejects(new GeminiVoiceRouter(textClient(route)).route(new Uint8Array([1]), "audio/mp3"));
});

test("provider failures and incomplete outputs never become commands", async () => {
  for (const response of [new Response("unavailable", { status: 429 }),
    Response.json({ status: "failed", steps: [] }), Response.json({ status: "completed", steps: [] })]) {
    const client = new GeminiClient("test-placeholder", async () => response);
    await assert.rejects(new GeminiVoiceRouter(client).route(new Uint8Array([1]), "audio/wav"));
  }
  let requests = 0;
  await assert.rejects(new GeminiClient("", async () => { requests++; return Response.json({}); }).text({}, 1000));
  assert.equal(requests, 0);
});

test("Gemini grounded guide retains teacher facts and source attribution", async () => {
  const generator = new GeminiExplanationGenerator(clientFor([{ type: "text", text: "선생님의 순서를 따라 주세요." }], body => {
    const input = JSON.parse(String(body.input));
    assert.equal(input.teacherProvidedItem.id, "kit");
    assert.match(String(body.system_instruction), /교사가 제공한 JSON/);
  }));
  const result = await generator.generate({ item: { id: "kit", name: "키트", shortDescription: "관찰 도구",
    usageSteps: ["확인"], safetyNotes: ["먹지 않기"], audience: "중학생" } });
  assert.equal(result.source, "gemini");
});

function wav(): Buffer {
  const audio = Buffer.alloc(48);
  audio.write("RIFF", 0); audio.writeUInt32LE(40, 4); audio.write("WAVEfmt ", 8);
  audio.writeUInt32LE(16, 16); audio.writeUInt16LE(1, 20); audio.writeUInt16LE(1, 22);
  audio.writeUInt32LE(24000, 24); audio.writeUInt32LE(48000, 28);
  audio.writeUInt16LE(2, 32); audio.writeUInt16LE(16, 34); audio.write("data", 36); audio.writeUInt32LE(4, 40);
  return audio;
}
test("Gemini TTS preserves exact text and requests documented unary WAV format", async () => {
  const audio = wav();
  const synth = new GeminiSpeechSynthesizer(clientFor([{ type: "audio", mime_type: "audio/wav", data: audio.toString("base64") }], body => {
    assert.equal(body.model, "gemini-3.8-flash-lite-tts");
    assert.deepEqual(body.response_format, { type: "audio", mime_type: "audio/wav", sample_rate: 24000 });
    assert.deepEqual(body.input, [{ type: "user_input", content: [{ type: "text", text: "배부가 끝났습니다." }] }]);
    assert.deepEqual(body.generation_config, { speech_config: [{ voice: "Kore" }] });
  }));
  assert.deepEqual(Buffer.from(await synth.synthesize("배부가 끝났습니다.")), audio);
  await assert.rejects(new GeminiSpeechSynthesizer(clientFor([{ type: "audio", mime_type: "audio/wav", data: "AAAA" }])).synthesize("테스트"));
});

test("speech HTTP contract delivers WAV and rejects unavailable invalid or failed synthesis", async context => {
  const repository: SupplyItemRepository = { async findAll() { return []; }, async findById() { return null; },
    async upsert(item) { return item; }, async delete() { return false; } };
  let calls = 0;
  const server = createAppServer({ repository, guideService: new GuideService(repository, { async generate() { throw Error("unused"); } }, true),
    adminToken: "test", temiClientToken: "test-token", model: "gemini-3.8-flash", openAiConfigured: false, geminiConfigured: true,
    speechSynthesizer: { async synthesize(text) { calls++; if (text === "실패") throw Error("test"); return wav(); } } });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  context.after(() => new Promise<void>(resolve => server.close(() => resolve())));
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const request = (text: string) => fetch(`${base}/api/v1/speech`, { method: "POST", headers: {
    Authorization: "Bearer test-token", "Content-Type": "application/json" }, body: JSON.stringify({ text }) });
  const good = await request("안녕");
  assert.equal(good.status, 200); assert.equal(good.headers.get("content-type"), "audio/wav");
  assert.deepEqual(Buffer.from(await good.arrayBuffer()), wav());
  assert.equal((await request("")).status, 400);
  assert.equal((await request("x".repeat(2401))).status, 400);
  assert.equal(calls, 1);
  assert.equal((await request("실패")).status, 502);
  const health = await (await fetch(`${base}/health`)).json() as { data: { primary: { provider: string }; fallback: { provider: string } } };
  assert.equal(health.data.primary.provider, "gemini");
  assert.equal(health.data.fallback.provider, "teacher_fallback");
});
