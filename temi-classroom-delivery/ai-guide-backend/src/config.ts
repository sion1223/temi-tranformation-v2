import { resolve } from "node:path";

export interface AppConfig {
  host: string;
  port: number;
  dataFile: string;
  staffDirectoryFile: string;
  adminToken: string;
  temiClientToken: string;
  geminiApiKey: string;
  bazeApiKey: string;
  bazeBaseUrl: string;
  sttModel: string;
  geminiModel: string;
  geminiTimeoutMs: number;
  geminiTtsModel: string;
  geminiVoice: string;
  geminiTtsTimeoutMs: number;
  voiceRouterModel: string;
  voiceRouterTimeoutMs: number;
  maxTranscriptionDurationMs: number;
  fallbackOnProviderError: boolean;
}

export function loadConfig(environment: NodeJS.ProcessEnv = process.env): AppConfig {
  const port = Number(environment.PORT ?? "8787");
  if (!Number.isInteger(port) || port < 1 || port > 65_535) throw new Error("PORT는 1~65535 사이의 정수여야 합니다.");
  const geminiModel = model(environment.GEMINI_MODEL, "gemini-3.8-flash");
  const bazeApiKey = environment.BAZE_API_KEY?.trim() || "";
  const bazeBaseUrl = environment.BAZE_BASE_URL?.trim() || "https://factchat.mindlogic-kr-api.com/v1/gateway";
  if (!/^https:\/\/[^\s]+$/.test(bazeBaseUrl)) throw new Error("BAZE_BASE_URL은 https 주소여야 합니다.");
  const sttModel = environment.SONIOX_STT_MODEL?.trim() || "stt-async-v6";
  if (!/^stt-[a-z0-9.-]+$/.test(sttModel)) throw new Error("SONIOX_STT_MODEL 이름이 올바르지 않습니다.");
  return {
    host: environment.HOST?.trim() || "0.0.0.0",
    port,
    dataFile: resolve(environment.DATA_FILE?.trim() || "./data/items.json"),
    staffDirectoryFile: resolve(environment.STAFF_DIRECTORY_FILE?.trim() || "./data/staff-directory.json"),
    adminToken: environment.ADMIN_TOKEN?.trim() || "",
    temiClientToken: environment.TEMI_CLIENT_TOKEN?.trim() || "",
    geminiApiKey: environment.GEMINI_API_KEY?.trim() || "",
    bazeApiKey,
    bazeBaseUrl,
    sttModel,
    geminiModel,
    geminiTimeoutMs: timeout(environment.GEMINI_TIMEOUT_MS ?? "10000", "GEMINI_TIMEOUT_MS"),
    geminiTtsModel: model(environment.GEMINI_TTS_MODEL, bazeApiKey ? "gemini-3.1-flash-tts-preview" : "gemini-3.8-flash-lite-tts"),
    geminiVoice: environment.GEMINI_TTS_VOICE?.trim() || "Kore",
    geminiTtsTimeoutMs: timeout(environment.GEMINI_TTS_TIMEOUT_MS ?? "40000", "GEMINI_TTS_TIMEOUT_MS"),
    voiceRouterModel: model(environment.GEMINI_VOICE_ROUTER_MODEL, geminiModel),
    voiceRouterTimeoutMs: timeout(environment.VOICE_ROUTER_TIMEOUT_MS ?? "40000", "VOICE_ROUTER_TIMEOUT_MS"),
    maxTranscriptionDurationMs: duration(environment.MAX_TRANSCRIPTION_DURATION_MS ?? "20000"),
    fallbackOnProviderError: (environment.FALLBACK_ON_PROVIDER_ERROR ?? "true").toLowerCase() !== "false",
  };
}

function model(value: string | undefined, fallback: string): string {
  const name = value?.trim() || fallback;
  if (!/^gemini-[a-z0-9.-]+$/.test(name)) throw new Error("Gemini 모델 이름이 필요합니다.");
  return name;
}
function timeout(value: string, name: string): number {
  const number = Number(value);
  if (!Number.isInteger(number) || number < 1_000 || number > 60_000) throw new Error(name + " timeout은 1000~60000 사이여야 합니다.");
  return number;
}
function duration(value: string): number {
  const number = Number(value);
  if (!Number.isInteger(number) || number < 1000 || number > 20000) throw new Error("MAX_TRANSCRIPTION_DURATION_MS는 1000~20000 사이여야 합니다.");
  return number;
}
