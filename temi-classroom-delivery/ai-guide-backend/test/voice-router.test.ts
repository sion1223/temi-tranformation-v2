import assert from "node:assert/strict";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import test from "node:test";
import OpenAI from "openai";
import { OpenAiAudioVoiceRouter } from "../src/voice-router.js";

test("audio LLM receives raw WAV and is forced to return one routing function", async (context) => {
  let requestPath = "";
  let authorization = "";
  let requestBody: Record<string, unknown> = {};
  const server = createServer(async (request, response) => {
    requestPath = request.url ?? "";
    authorization = request.headers.authorization ?? "";
    const chunks: Buffer[] = [];
    for await (const chunk of request) chunks.push(Buffer.from(chunk as Uint8Array));
    requestBody = JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown>;
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({
      id: "chatcmpl_voice_test",
      object: "chat.completion",
      created: 1_788_000_000,
      model: "gpt-audio-1.5",
      choices: [
        {
          index: 0,
          finish_reason: "tool_calls",
          message: {
            role: "assistant",
            content: null,
            refusal: null,
            tool_calls: [
              {
                id: "call_route",
                type: "function",
                function: {
                  name: "route_voice",
                  arguments: JSON.stringify({
                    transcript: "홈베이스로 돌아가 줘",
                    destination: "robot_command",
                  }),
                },
              },
            ],
          },
        },
      ],
      usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
    }));
  });
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });
  context.after(() => new Promise<void>((resolve, reject) => {
    server.close((error) => error === undefined ? resolve() : reject(error));
  }));

  const client = new OpenAI({
    apiKey: "test-only-key",
    baseURL: `http://127.0.0.1:${(server.address() as AddressInfo).port}/v1`,
    maxRetries: 0,
  });
  const audio = Buffer.from([0x52, 0x49, 0x46, 0x46]);
  const result = await new OpenAiAudioVoiceRouter(
    "test-only-key",
    "gpt-audio-1.5",
    client,
  ).route(audio, "audio/wav");

  assert.equal(requestPath, "/v1/chat/completions");
  assert.equal(authorization, "Bearer test-only-key");
  assert.equal(requestBody.model, "gpt-audio-1.5");
  assert.equal(requestBody.store, false);
  assert.equal((requestBody.tool_choice as { function: { name: string } }).function.name, "route_voice");
  const messages = requestBody.messages as Array<{ content: unknown }>;
  const content = messages[1]?.content as Array<Record<string, unknown>>;
  const inputAudio = content[1]?.input_audio as { data: string; format: string };
  assert.equal(inputAudio.data, audio.toString("base64"));
  assert.equal(inputAudio.format, "wav");
  assert.equal(result.transcript, "홈베이스로 돌아가 줘");
  assert.equal(result.destination, "robot_command");
  assert.equal(result.model, "gpt-audio-1.5");
});
