import assert from "node:assert/strict";
import test from "node:test";
import { loadConfig } from "../src/config.js";

test("config selects Gemini for voice understanding, guides and TTS", () => {
  const config = loadConfig({});
  assert.equal(config.geminiModel, "gemini-3.8-flash");
  assert.equal(config.voiceRouterModel, "gemini-3.8-flash");
  assert.equal(config.geminiTtsModel, "gemini-3.8-flash-lite-tts");
  assert.equal(config.geminiVoice, "Kore");
  assert.equal(config.geminiApiKey, "");
  assert.equal(config.maxTranscriptionDurationMs, 20000);
});
test("only Gemini settings select the production provider; old credentials are ignored", () => {
  const config = loadConfig({ OPENAI_API_KEY: "unused-test", LUNA_MODEL: "unused-model", NVIDIA_NIM_BASE_URL: "unused-url",
    GEMINI_API_KEY: "gemini-test", GEMINI_MODEL: "gemini-test", GEMINI_TTS_VOICE: "Puck",
    GEMINI_VOICE_ROUTER_MODEL: "gemini-voice-test", GEMINI_TTS_TIMEOUT_MS: "45000", FALLBACK_ON_PROVIDER_ERROR: "false" });
  assert.equal(config.geminiApiKey, "gemini-test");
  assert.equal(config.geminiModel, "gemini-test");
  assert.equal(config.voiceRouterModel, "gemini-voice-test");
  assert.equal(config.geminiVoice, "Puck");
  assert.equal(config.geminiTtsTimeoutMs, 45000);
  assert.equal(config.fallbackOnProviderError, false);
  assert.equal(loadConfig({ OPENAI_API_KEY: "unused-test" }).geminiApiKey, "");
});
test("invalid model duration timeout and port settings are rejected", () => {
  for (const values of [{ GEMINI_MODEL: "gpt-audio" }, { GEMINI_TTS_MODEL: "other-tts" },
    { GEMINI_TIMEOUT_MS: "999" }, { VOICE_ROUTER_TIMEOUT_MS: "60001" },
    { GEMINI_TTS_TIMEOUT_MS: "NaN" }, { MAX_TRANSCRIPTION_DURATION_MS: "20001" }, { PORT: "0" }]) {
    assert.throws(() => loadConfig(values));
  }
});
