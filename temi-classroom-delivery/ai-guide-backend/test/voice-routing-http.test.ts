import assert from "node:assert/strict";
import type { AddressInfo } from "node:net";
import test from "node:test";
import type { ExplanationGenerator } from "../src/explanation-generator.js";
import { GuideService } from "../src/guide-service.js";
import { createAppServer } from "../src/http-server.js";
import type { SupplyItem } from "../src/supply-item.js";
import type { SupplyItemRepository } from "../src/supply-item-repository.js";
import type { VoiceRoute, VoiceRouter } from "../src/voice-router.js";

const repository: SupplyItemRepository = {
  async findAll(): Promise<SupplyItem[]> { return []; },
  async findById(): Promise<SupplyItem | null> { return null; },
  async upsert(item): Promise<SupplyItem> { return item; },
  async delete(): Promise<boolean> { return false; },
};
const generator: ExplanationGenerator = {
  async generate() { return { text: "unused", model: "unused" }; },
};

test("authenticated temi client sends validated WAV to the LLM voice router", async (context) => {
  let receivedBytes = 0;
  let routed: VoiceRoute = {
    transcript: "오늘 날씨 알려 줘", destination: "temi_builtin", model: "gpt-audio-1.5",
  };
  const voiceRouter: VoiceRouter = {
    async route(audio) {
      receivedBytes = audio.byteLength;
      return routed;
    },
  };
  const server = createAppServer({
    repository,
    guideService: new GuideService(repository, generator, false),
    adminToken: "teacher-secret",
    temiClientToken: "robot-token",
    model: "gpt-5.6-luna",
    openAiConfigured: true,
    voiceRouter,
    voiceRouterModel: "gpt-audio-1.5",
    maxTranscriptionDurationMs: 20_000,
  });
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });
  context.after(() => new Promise<void>((resolve, reject) => {
    server.close((error) => error === undefined ? resolve() : reject(error));
  }));
  const baseUrl = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const audio = pcmWav(400);

  const unauthorized = await fetch(`${baseUrl}/api/v1/voice/route`, {
    method: "POST",
    headers: { "Content-Type": "audio/wav" },
    body: Uint8Array.from(audio).buffer,
  });
  assert.equal(unauthorized.status, 401);

  const response = await fetch(`${baseUrl}/api/v1/voice/route`, {
    method: "POST",
    headers: {
      Authorization: "Bearer robot-token",
      "Content-Type": "audio/wav",
    },
    body: Uint8Array.from(audio).buffer,
  });
  assert.equal(response.status, 200);
  const body = await response.json() as {
    data: { transcript: string; destination: string; model: string; durationMs: number };
  };
  assert.equal(body.data.transcript, "오늘 날씨 알려 줘");
  assert.equal(body.data.destination, "temi_builtin");
  assert.equal(body.data.model, "gpt-audio-1.5");
  assert.equal(body.data.durationMs, 400);
  assert.equal(receivedBytes, audio.byteLength);

  // The new structured action must survive the authenticated HTTP boundary unchanged.
  routed = { transcript: "볼륨 5로 설정", destination: "device_command", model: "gemini-3.8-flash",
    deviceCommand: { action: "volume_set", level: 5 } };
  const volumeResponse = await fetch(`${baseUrl}/api/v1/voice/route`, {
    method: "POST", headers: { Authorization: "Bearer robot-token", "Content-Type": "audio/wav" },
    body: Uint8Array.from(audio).buffer,
  });
  assert.equal(volumeResponse.status, 200);
  const volumeBody = await volumeResponse.json() as { data: VoiceRoute & { durationMs: number } };
  assert.deepEqual(volumeBody.data, { ...routed, durationMs: 400 });
});

function pcmWav(durationMs: number): Buffer {
  const sampleRate = 16_000;
  const dataSize = sampleRate * 2 * durationMs / 1_000;
  const buffer = Buffer.alloc(44 + dataSize);
  buffer.write("RIFF", 0, "ascii");
  buffer.writeUInt32LE(36 + dataSize, 4);
  buffer.write("WAVEfmt ", 8, "ascii");
  buffer.writeUInt32LE(16, 16);
  buffer.writeUInt16LE(1, 20);
  buffer.writeUInt16LE(1, 22);
  buffer.writeUInt32LE(sampleRate, 24);
  buffer.writeUInt32LE(sampleRate * 2, 28);
  buffer.writeUInt16LE(2, 32);
  buffer.writeUInt16LE(16, 34);
  buffer.write("data", 36, "ascii");
  buffer.writeUInt32LE(dataSize, 40);
  return buffer;
}
