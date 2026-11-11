import { loadConfig } from "./config.js";
import { UnavailableExplanationGenerator } from "./explanation-generator.js";
import { BazeClient, BazeGeminiExplanationGenerator, BazeGeminiSpeechSynthesizer, SonioxGeminiVoiceRouter, SonioxSpeechTranscriber } from "./baze.js";
import type { ExplanationGenerator } from "./explanation-generator.js";
import type { SpeechSynthesizer } from "./gemini.js";
import type { SpeechTranscriber } from "./speech-transcriber.js";
import type { VoiceRouter } from "./voice-router.js";
import { GeminiClient, GeminiExplanationGenerator, GeminiVoiceRouter, GeminiSpeechTranscriber, GeminiSpeechSynthesizer } from "./gemini.js";
import { GuideService } from "./guide-service.js";
import { createAppServer } from "./http-server.js";
import { SchoolAnswerService } from "./school-answer-service.js";
import { JsonTeacherDirectoryRepository } from "./staff-directory-repository.js";
import { JsonSupplyItemRepository } from "./supply-item-repository.js";

async function main(): Promise<void> {
  const config = loadConfig();
  if (config.temiClientToken.length === 0) {
    throw new Error("TEMI_CLIENT_TOKEN이 필요합니다. 인증 없는 temi API는 시작하지 않습니다.");
  }
  const repository = new JsonSupplyItemRepository(config.dataFile);
  await repository.initialize();
  const directoryRepository = new JsonTeacherDirectoryRepository(config.staffDirectoryFile);
  await directoryRepository.initialize();

  // BAZE gateway (Soniox STT + Gemini) takes priority; a direct Google key remains a fallback setup.
  const useBaze = config.bazeApiKey.length > 0;
  const configured = useBaze || config.geminiApiKey.length > 0;
  let generator: ExplanationGenerator;
  let voiceRouter: VoiceRouter | undefined;
  let speechTranscriber: SpeechTranscriber | undefined;
  let speechSynthesizer: SpeechSynthesizer | undefined;
  if (useBaze) {
    const baze = new BazeClient(config.bazeApiKey, config.bazeBaseUrl);
    generator = new BazeGeminiExplanationGenerator(baze, config.geminiModel, config.geminiTimeoutMs);
    speechTranscriber = new SonioxSpeechTranscriber(baze, config.sttModel, config.voiceRouterTimeoutMs);
    voiceRouter = new SonioxGeminiVoiceRouter(speechTranscriber, baze, config.voiceRouterModel, config.geminiTimeoutMs * 2);
    speechSynthesizer = new BazeGeminiSpeechSynthesizer(baze, config.geminiTtsModel, config.geminiVoice, config.geminiTtsTimeoutMs);
  } else if (configured) {
    const client = new GeminiClient(config.geminiApiKey);
    generator = new GeminiExplanationGenerator(client, config.geminiModel, config.geminiTimeoutMs);
    voiceRouter = new GeminiVoiceRouter(client, config.voiceRouterModel, config.voiceRouterTimeoutMs);
    speechTranscriber = new GeminiSpeechTranscriber(voiceRouter);
    speechSynthesizer = new GeminiSpeechSynthesizer(client, config.geminiTtsModel, config.geminiVoice, config.geminiTtsTimeoutMs);
  } else {
    generator = new UnavailableExplanationGenerator("BAZE_API_KEY 또는 GEMINI_API_KEY가 설정되지 않았습니다.");
  }
  const transcriptionModel = useBaze ? config.sttModel : config.voiceRouterModel;
  const guideService = new GuideService(
    repository,
    generator,
    config.fallbackOnProviderError,
    (error, itemId) => {
      console.error(JSON.stringify({
        timestamp: new Date().toISOString(),
        level: "error",
        event: "ai_generation_failed",
        itemId,
        error: error instanceof Error ? error.message : String(error),
      }));
    },
  );
  const schoolAnswerService = new SchoolAnswerService(
    directoryRepository,
    generator,
    config.fallbackOnProviderError,
    (error, question) => {
      console.error(JSON.stringify({
        timestamp: new Date().toISOString(),
        level: "error",
        event: "school_answer_generation_failed",
        questionLength: question.length,
        error: error instanceof Error ? error.message : String(error),
      }));
    },
  );
  const server = createAppServer({
    repository,
    guideService,
    adminToken: config.adminToken,
    temiClientToken: config.temiClientToken,
    model: config.geminiModel,
    openAiConfigured: false,
    geminiConfigured: configured,
    speechModel: config.geminiTtsModel,
    ...(speechSynthesizer ? { speechSynthesizer } : {}),
    directoryRepository,
    schoolAnswerService,
    ...(voiceRouter === undefined ? {} : { voiceRouter }),
    voiceRouterModel: config.voiceRouterModel,
    ...(speechTranscriber ? { speechTranscriber } : {}),
    transcriptionModel,
    transcriptionFallbackModel: "none",
    maxTranscriptionDurationMs: config.maxTranscriptionDurationMs,
  });

  server.listen(config.port, config.host, () => {
    console.log(JSON.stringify({
      timestamp: new Date().toISOString(),
      level: "info",
      event: "server_started",
      host: config.host,
      port: config.port,
      primaryModel: config.geminiModel,
      fallbackModel: "teacher_fallback",
      voiceRouterModel: config.voiceRouterModel,
      provider: useBaze ? "baze" : "google",
      transcriptionModel,
      transcriptionFallbackModel: "none",
      geminiConfigured: configured,
      speechModel: config.geminiTtsModel,
      directoryFile: config.staffDirectoryFile,
    }));
  });

  const shutdown = (signal: string): void => {
    console.log(JSON.stringify({
      timestamp: new Date().toISOString(),
      level: "info",
      event: "server_stopping",
      signal,
    }));
    server.close(() => process.exit(0));
  };
  process.on("SIGINT", () => shutdown("SIGINT"));
  process.on("SIGTERM", () => shutdown("SIGTERM"));
}

main().catch((error: unknown) => {
  console.error(JSON.stringify({
    timestamp: new Date().toISOString(),
    level: "error",
    event: "startup_failed",
    error: error instanceof Error ? error.message : String(error),
  }));
  process.exitCode = 1;
});
