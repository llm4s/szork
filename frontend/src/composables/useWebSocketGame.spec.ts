// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { TURN_LOST, TURN_TIMEOUT_MS, useWebSocketGame } from "./useWebSocketGame";
import { FakeWebSocket } from "@/test/FakeWebSocket";
import { SESSION_EXPIRED } from "@/types/WebSocketProtocol";

const latest = () => FakeWebSocket.latest();

const flags = { ttsEnabled: false, sttEnabled: true, imageEnabled: true, musicEnabled: false };

const caves = { id: "caves", name: "Caves", prompt: "an underground realm" };

/** A connected game whose opening response had message index 2. */
async function startedGame() {
  const game = useWebSocketGame();
  const starting = game.startNewGame({ theme: caves });
  latest().open();
  await starting;
  latest().receive("gameStarted", {
    ...flags,
    sessionId: "sess-1",
    gameId: "game-1",
    title: "The Echoing Cavern",
    text: "You are in a cave.",
    messageIndex: 2,
    hasImage: false,
    hasMusic: false,
  });
  return game;
}

/** Let the client's reconnection timer fire and the new socket open. */
async function reconnect() {
  await vi.advanceTimersByTimeAsync(1_000);
  latest().open();
}

describe("useWebSocketGame", () => {
  beforeEach(() => {
    FakeWebSocket.instances = [];
    vi.useFakeTimers();
    vi.stubGlobal("WebSocket", FakeWebSocket);
    vi.spyOn(console, "log").mockImplementation(() => {});
    vi.spyOn(console, "error").mockImplementation(() => {});
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("asks for a new game's features, with images off when the player turned them off", async () => {
    const game = useWebSocketGame();
    const starting = game.startNewGame({
      theme: caves,
      artStyle: "pixel",
      imageGeneration: false,
      outline: null,
      features: { tts: true, music: false },
    });
    latest().open();
    await starting;
    expect(latest().sentMessages()).toEqual([
      {
        type: "newGame",
        theme: "an underground realm",
        themeName: "Caves",
        artStyle: "pixel",
        adventureOutline: null,
        tts: true,
        music: false,
        image: false,
      },
    ]);
  });

  it("reports an interrupted start without asking for a second game on reconnect", async () => {
    const game = useWebSocketGame();
    const starting = game.startNewGame({ theme: caves });
    latest().open();
    await starting;
    expect(latest().sentTypes()).toEqual(["newGame"]);

    latest().drop();
    expect(game.startFailed.value).toBeNull();
    await reconnect();

    expect(game.isConnected.value).toBe(true);
    expect(latest().sentTypes()).toEqual([]);
    expect(game.startFailed.value).toBe("Lost the connection while starting the adventure. Check your saved games.");
    expect(game.errorMessage.value).toBe(game.startFailed.value);
    expect(game.errorSnackbar.value).toBe(true);
  });

  it("reports an interrupted start when reconnection attempts run out", async () => {
    const game = useWebSocketGame();
    const starting = game.startNewGame({ theme: caves });
    latest().open();
    await starting;

    latest().drop();
    for (let attempt = 1; attempt <= 5; attempt++) {
      await vi.advanceTimersByTimeAsync(1_000 * attempt);
      latest().drop();
    }

    expect(game.isConnected.value).toBe(false);
    expect(game.startFailed.value).toBe("Lost the connection while starting the adventure. Check your saved games.");
    expect(game.errorSnackbar.value).toBe(true);
    expect(FakeWebSocket.instances.flatMap((socket) => socket.sentTypes())).toEqual(["newGame"]);
  });

  it("sends the first start after reconnecting if it was still queued", async () => {
    const game = useWebSocketGame();
    const starting = game.startNewGame({ theme: caves });
    latest().open();
    latest().drop();
    await starting;
    expect(latest().sentTypes()).toEqual([]);

    await reconnect();

    expect(latest().sentTypes()).toEqual(["newGame"]);
    expect(game.startFailed.value).toBeNull();
  });

  it("resumes the session when a command is sent while waiting to reconnect", async () => {
    const game = await startedGame();
    latest().drop();

    // Before the reconnection timer fires: the same client reconnects now
    const sending = game.sendCommand("look");
    expect(FakeWebSocket.instances).toHaveLength(2);
    latest().open();
    await sending;

    expect(latest().sentMessages().slice(0, 2)).toMatchObject([
      { type: "resumeSession", sessionId: "sess-1" },
      { type: "streamCommand", command: "look", imageGeneration: true },
    ]);
    // The superseded reconnection timer does not open another socket
    await vi.advanceTimersByTimeAsync(60_000);
    expect(FakeWebSocket.instances).toHaveLength(2);
  });

  it("resumes the session after the reconnection attempts run out", async () => {
    const game = await startedGame();
    latest().drop();
    for (let attempt = 1; attempt <= 5; attempt++) {
      await vi.advanceTimersByTimeAsync(1_000 * attempt);
      latest().drop(); // the server is still down
    }
    await vi.advanceTimersByTimeAsync(60_000);
    expect(FakeWebSocket.instances).toHaveLength(6);
    expect(game.isConnected.value).toBe(false);

    const sending = game.sendCommand("look");
    latest().open();
    await sending;

    expect(latest().sentTypes().slice(0, 2)).toEqual(["resumeSession", "streamCommand"]);
    expect(game.isConnected.value).toBe(true);
  });

  it("resumes after an automatic reconnection", async () => {
    await startedGame();
    latest().drop();
    await reconnect();
    expect(latest().sentMessages()).toEqual([{ type: "resumeSession", sessionId: "sess-1" }]);
  });

  it("reloads the game when the streamed response was sent while disconnected", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");
    expect(game.isStreaming.value).toBe(true);

    latest().drop(); // streamComplete is sent now, and lost
    await reconnect();
    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 4,
      turnInProgress: false,
    });
    await vi.advanceTimersByTimeAsync(0); // the reload is sent asynchronously

    expect(game.isStreaming.value).toBe(false);
    expect(game.awaitingResponse.value).toBe(false);
    expect(latest().sentMessages()).toContainEqual({
      type: "loadGame",
      gameId: "game-1",
      tts: false,
      stt: true,
      music: false,
      image: true,
    });
  });

  it("keeps waiting when the server has not finished the turn", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");

    latest().drop();
    await reconnect();
    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 2,
      turnInProgress: true,
    });
    await vi.advanceTimersByTimeAsync(0);

    expect(game.isStreaming.value).toBe(true);
    expect(latest().sentTypes()).not.toContain("loadGame");

    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: false,
      hasMusic: false,
    });
    expect(game.isStreaming.value).toBe(false);
    expect(game.messages.value[game.messages.value.length - 1].text).toBe("You go north.");
  });

  it("ends the wait and offers the command back when the server never received it", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");

    latest().drop(); // the command was lost with the connection
    await reconnect();
    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 2,
      turnInProgress: false,
    });

    expect(game.awaitingResponse.value).toBe(false);
    expect(game.isStreaming.value).toBe(false);
    expect(game.messages.value.at(-1)?.text).toBe(`Error: ${TURN_LOST}`);
    expect(game.offeredCommand.value).toBe("go north");
    expect(latest().sentTypes()).not.toContain("loadGame");
  });

  it("keeps waiting for a command that was queued while offline, which the server gets after the resume", async () => {
    const game = await startedGame();
    latest().drop();
    const sending = game.sendCommand("look");
    latest().open();
    await sending;
    expect(latest().sentTypes()).toEqual(["resumeSession", "streamCommand"]);

    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 2,
      turnInProgress: false,
    });
    expect(game.awaitingResponse.value).toBe(true);
    expect(game.offeredCommand.value).toBeNull();
  });

  it("offers a spoken command back as it was heard", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=");
    latest().receive("transcription", { text: "open the door" });

    latest().drop();
    await reconnect();
    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 2,
      turnInProgress: false,
    });
    expect(game.offeredCommand.value).toBe("open the door");
  });

  it("asks again for a game whose load was sent on a connection that dropped", async () => {
    const game = useWebSocketGame();
    const loading = game.loadGame("game-1", { tts: false });
    latest().open();
    await loading;
    expect(latest().sentTypes()).toEqual(["loadGame"]);

    latest().drop(); // gameLoaded never arrives
    await reconnect();
    expect(latest().sentMessages()).toEqual([{ type: "loadGame", gameId: "game-1", tts: false }]);
  });

  it("sends a load queued while reconnecting once, not twice", async () => {
    const game = await startedGame();
    latest().drop();
    const loading = game.loadGame("game-2");
    await reconnect();
    await loading;
    expect(
      latest()
        .sentTypes()
        .filter((t) => t === "loadGame")
    ).toHaveLength(1);
  });

  it("leaves a game that was deleted, and does not resume its session", async () => {
    const game = await startedGame();
    await game.sendCommand("look");
    latest().receive("gameDeleted", { gameId: "game-other" });
    expect(game.gameDeleted.value).toBe(false);

    latest().receive("gameDeleted", { gameId: "game-1" });
    expect(game.gameDeleted.value).toBe(true);
    expect(game.awaitingResponse.value).toBe(false);
    expect(game.sessionId.value).toBeNull();

    latest().drop();
    await reconnect();
    expect(latest().sentTypes()).not.toContain("resumeSession");
    game.clearMessages();
    expect(game.gameDeleted.value).toBe(false);
  });

  it("knows the adventure's title from the server, and forgets it with the game", async () => {
    const game = await startedGame();
    expect(game.adventureTitle.value).toBe("The Echoing Cavern");
    game.clearMessages();
    expect(game.adventureTitle.value).toBeNull();

    const loading = game.loadGame("game-1");
    await loading;
    latest().receive("gameLoaded", {
      ...flags,
      sessionId: "sess-2",
      gameId: "game-1",
      title: "The Lost Mine",
      messageIndex: 3,
      conversation: [],
    });
    expect(game.adventureTitle.value).toBe("The Lost Mine");
  });

  it("sends a recording's format with it", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=", true, "audio/mp4");
    expect(latest().sentMessages()).toContainEqual(
      expect.objectContaining({
        type: "audioCommand",
        audio: "YXVkaW8=",
        imageGeneration: true,
        mimeType: "audio/mp4",
      })
    );
  });

  it("reloads an expired session with the features it had", async () => {
    await startedGame();
    latest().receive("error", { error: "Session expired", details: SESSION_EXPIRED });
    await vi.advanceTimersByTimeAsync(0); // the reload is sent asynchronously

    expect(latest().sentMessages()).toContainEqual({
      type: "loadGame",
      gameId: "game-1",
      tts: false,
      stt: true,
      music: false,
      image: true,
    });
  });

  it("waits for the response to a voice command and sends the image toggle", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=", false);
    expect(game.awaitingResponse.value).toBe(true);
    expect(latest().sentMessages()).toContainEqual(
      expect.objectContaining({ type: "audioCommand", audio: "YXVkaW8=", imageGeneration: false })
    );

    latest().receive("transcription", { text: "look" });
    expect(game.awaitingResponse.value).toBe(true);
    latest().receive("streamComplete", {
      text: "A new room.",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: false,
      hasMusic: false,
    });
    expect(game.awaitingResponse.value).toBe(false);

    const response = game.messages.value[game.messages.value.length - 1];
    expect(response.text).toBe("A new room.");
    expect(response.imageLoading).toBe(false);
  });

  it("streams the answer to a voice command into one message, after what was heard", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=");
    latest().receive("transcription", { text: "go north" });
    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    latest().receive("textChunk", { text: "nor", chunkNumber: 2 });
    expect(game.messages.value.map((m) => m.text)).toEqual(["You are in a cave.", "go north", "You go nor"]);
    expect(game.messages.value.at(-1)?.isStreaming).toBe(true);
    expect(game.isStreaming.value).toBe(true);

    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 2,
      duration: 10,
      hasImage: true,
      hasMusic: false,
    });
    expect(game.messages.value.map((m) => m.text)).toEqual(["You are in a cave.", "go north", "You go north."]);
    expect(game.messages.value.at(-1)).toMatchObject({ isStreaming: false, messageIndex: 4, imageLoading: true });
    expect(game.isStreaming.value).toBe(false);
    expect(game.awaitingResponse.value).toBe(false);
  });

  it("leaves no empty message behind a voice command that fails before its answer starts", async () => {
    const game = await startedGame();
    // The recording could not be transcribed (or too many commands are waiting): nothing was heard
    await game.sendAudioCommand("YXVkaW8=");
    latest().receive("error", { error: "Failed to transcribe audio" });
    // What was heard is too long, or its turn failed
    await game.sendAudioCommand("YXVkaW8=");
    latest().receive("transcription", { text: "go north" });
    latest().receive("error", { error: "Command failed" });

    expect(game.awaitingResponse.value).toBe(false);
    expect(game.isStreaming.value).toBe(false);
    expect(game.messages.value.map((m) => m.text)).toEqual([
      "You are in a cave.",
      "Error: Failed to transcribe audio",
      "go north",
      "Error: Command failed",
    ]);
  });

  it("goes on streaming a voice command's answer after a reconnection that lost its transcription", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=");
    latest().drop();
    await reconnect();
    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 2,
      turnInProgress: true,
    });
    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    expect(game.messages.value.at(-1)).toMatchObject({ text: "You go ", isStreaming: true });
  });

  it("shows a voice command's late answer whole once the wait for it has ended", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=");
    await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS);
    const failed = game.messages.value.length;
    latest().receive("transcription", { text: "go north" });
    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    expect(game.awaitingResponse.value).toBe(false);
    expect(game.messages.value).toHaveLength(failed + 1);

    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: false,
      hasMusic: false,
    });
    expect(game.messages.value.slice(failed).map((m) => m.text)).toEqual(["go north", "You go north."]);
  });

  it("sends a recording again, to be transcribed afresh, when its session has expired", async () => {
    const game = await startedGame();
    await game.sendAudioCommand("YXVkaW8=", true, "audio/mp4");
    latest().receive("transcription", { text: "go north" });
    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    latest().drop();
    await reconnect();
    latest().receive("error", { error: "Session expired", details: SESSION_EXPIRED });
    await vi.advanceTimersByTimeAsync(0); // the reload is sent asynchronously
    latest().receive("gameLoaded", {
      ...flags,
      sessionId: "sess-2",
      gameId: "game-1",
      messageIndex: 2,
      conversation: [{ role: "assistant", content: "You are in a cave." }],
    });
    await vi.advanceTimersByTimeAsync(0); // the recording is sent again asynchronously
    expect(latest().sentMessages().at(-1)).toMatchObject({
      type: "audioCommand",
      audio: "YXVkaW8=",
      imageGeneration: true,
      mimeType: "audio/mp4",
    });

    latest().receive("transcription", { text: "go north" });
    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    expect(game.messages.value.map((m) => m.text)).toEqual(["You are in a cave.", "go north", "You go "]);
  });

  it("asks for no image with a voice command when the session has images off", async () => {
    const game = await startedGame();
    game.imageEnabled.value = false;
    await game.sendAudioCommand("YXVkaW8=");
    expect(latest().sentMessages()).toContainEqual(
      expect.objectContaining({ type: "audioCommand", audio: "YXVkaW8=", imageGeneration: false })
    );
  });

  it("streams a response into one message, replaced by the final text", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");
    expect(latest().sentMessages()).toContainEqual(
      expect.objectContaining({
        type: "streamCommand",
        command: "go north",
        imageGeneration: true,
      })
    );

    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    latest().receive("textChunk", { text: "nor", chunkNumber: 2 });
    const streaming = game.messages.value[game.messages.value.length - 1];
    expect(streaming.text).toBe("You go nor");
    expect(streaming.isStreaming).toBe(true);

    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 2,
      duration: 10,
      hasImage: true,
      hasMusic: false,
    });
    const response = game.messages.value[game.messages.value.length - 1];
    expect(game.messages.value.map((m) => m.text)).toEqual(["You are in a cave.", "go north", "You go north."]);
    expect(response.isStreaming).toBe(false);
    expect(response.messageIndex).toBe(4);
    expect(response.imageLoading).toBe(true);
    expect(game.isStreaming.value).toBe(false);
  });

  it("attaches media to the response with the same message index", async () => {
    const game = await startedGame();
    latest().receive("streamComplete", {
      text: "Room A",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: true,
      hasMusic: false,
    });
    latest().receive("streamComplete", {
      text: "Room B",
      messageIndex: 6,
      totalChunks: 1,
      duration: 10,
      hasImage: true,
      hasMusic: false,
    });
    const [, roomA, roomB] = game.messages.value;

    // Out of order: the later response's image arrives first, the earlier one's fails
    latest().receive("imageReady", { messageIndex: 6, image: "Yg==" });
    latest().receive("mediaFailed", { messageIndex: 4, kind: "image" });

    expect(roomB.image).toBe("data:image/png;base64,Yg==");
    expect(roomB.imageLoading).toBe(false);
    expect(roomA.image).toBeUndefined();
    expect(roomA.imageLoading).toBe(false);
  });

  it("plays music and narration through the callbacks", async () => {
    const game = await startedGame();
    const music = vi.fn();
    const narration = vi.fn();
    game.setPlayBackgroundMusicCallback(music);
    game.setPlayAudioNarrationCallback(narration);

    latest().receive("streamComplete", {
      text: "Hello",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: false,
      hasMusic: true,
    });
    latest().receive("narrationReady", { messageIndex: 4, audio: "c3BlZWNo" });
    latest().receive("musicReady", { messageIndex: 4, music: "bXVzaWM=", mood: "calm" });

    expect(narration).toHaveBeenCalledWith("c3BlZWNo");
    expect(music).toHaveBeenCalledWith("data:audio/mpeg;base64,bXVzaWM=", "calm");
  });

  it("plays only the narration of the latest answer, until the next one's words appear", async () => {
    const game = await startedGame();
    const narration = vi.fn();
    const stop = vi.fn();
    game.setPlayAudioNarrationCallback(narration);
    game.setStopAudioNarrationCallback(stop);

    // The next command is sent, and its answer has not begun: the player is still reading the last one
    await game.sendCommand("go north");
    latest().receive("narrationReady", { messageIndex: 2, audio: "b3BlbmluZw==" });
    expect(narration.mock.calls).toEqual([["b3BlbmluZw=="]]);

    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 });
    latest().receive("narrationReady", { messageIndex: 2, audio: "b3BlbmluZw==" });
    expect(stop).not.toHaveBeenCalled();
    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: false,
      hasMusic: false,
    });
    latest().receive("narrationReady", { messageIndex: 2, audio: "b3BlbmluZw==" });
    expect(narration).toHaveBeenCalledTimes(1);
    expect(stop).toHaveBeenCalledTimes(1); // the last answer's, if it is still playing

    latest().receive("narrationReady", { messageIndex: 4, audio: "bm9ydGg=" });
    expect(narration).toHaveBeenLastCalledWith("bm9ydGg=");
  });

  it("does not play the narration of a game the player has left for another", async () => {
    const game = await startedGame();
    const narration = vi.fn();
    game.setPlayAudioNarrationCallback(narration);
    game.clearMessages();
    latest().receive("narrationReady", { messageIndex: 2, audio: "b3BlbmluZw==" });
    await game.loadGame("game-2");
    latest().receive("narrationReady", { messageIndex: 2, audio: "b3BlbmluZw==" });
    expect(narration).not.toHaveBeenCalled();
  });

  it("shows and plays the adventure library's media from its URLs", async () => {
    const game = await startedGame();
    const music = vi.fn();
    game.setPlayBackgroundMusicCallback(music);

    latest().receive("streamComplete", {
      text: "A hall",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: true,
      hasMusic: true,
    });
    latest().receive("imageReady", { messageIndex: 4, url: "/api/library/adventures/a/images/hall.pixel.jpg?v=1" });
    latest().receive("musicReady", { messageIndex: 4, mood: "mystery", url: "/api/library/music/mystery.mp3?v=1" });

    expect(game.messages.value.at(-1)?.image).toBe("/api/library/adventures/a/images/hall.pixel.jpg?v=1");
    expect(music).toHaveBeenCalledWith("/api/library/music/mystery.mp3?v=1", "mystery");
  });

  it("starts a library adventure by its id, leaving the outline to the server", async () => {
    const game = useWebSocketGame();
    const starting = game.startNewGame({ outline: null, features: { tts: false }, adventureId: "the-lost-mine" });
    latest().open();
    await starting;
    expect(latest().sentMessages()).toEqual([
      { type: "newGame", adventureId: "the-lost-mine", tts: false, image: true },
    ]);
  });

  it("reports a game that cannot be loaded through loadFailed, not as a message", async () => {
    const game = useWebSocketGame();
    const loading = game.loadGame("missing");
    latest().open();
    await loading;
    latest().receive("error", { error: "Failed to load game", details: "missing" });

    expect(game.loadFailed.value).toBe("Failed to load game: missing");
    expect(game.messages.value).toEqual([]);
    expect(game.errorSnackbar.value).toBe(true);

    // A later error is shown in the game, not as a failed load
    game.loadFailed.value = null;
    latest().receive("error", { error: "Command failed" });
    expect(game.loadFailed.value).toBeNull();
    expect(game.messages.value[0].text).toBe("Error: Command failed");
  });

  it("shows a loaded game's history and current scene", async () => {
    const game = useWebSocketGame();
    const loading = game.loadGame("game-1");
    latest().open();
    await loading;
    const scene = { locationName: "Cave", exits: [], items: [], npcs: [] };
    latest().receive("gameLoaded", {
      ...flags,
      sessionId: "sess-2",
      gameId: "game-1",
      conversation: [
        { role: "assistant", content: "You are in a cave." },
        { role: "user", content: "look" },
        { role: "assistant", content: "It is dark." },
      ],
      messageIndex: 3,
      currentScene: scene,
    });

    expect(game.messages.value.map((m) => [m.isUser, m.text])).toEqual([
      [false, "You are in a cave."],
      [true, "look"],
      [false, "It is dark."],
    ]);
    expect(game.messages.value[2].scene).toEqual(scene);
    expect(game.sessionId.value).toBe("sess-2");
    expect(game.loadFailed.value).toBeNull();
  });

  it("reloads when the response to the first command after loading was lost", async () => {
    const game = useWebSocketGame();
    const loading = game.loadGame("game-1");
    latest().open();
    await loading;
    latest().receive("gameLoaded", {
      ...flags,
      sessionId: "sess-2",
      gameId: "game-1",
      messageIndex: 3,
      conversation: [{ role: "assistant", content: "You are in a cave." }],
    });
    await game.sendCommand("go north");

    latest().drop(); // streamComplete is sent now, and lost
    await reconnect();
    expect(latest().sentMessages()[0]).toEqual({ type: "resumeSession", sessionId: "sess-2" });
    latest().receive("sessionResumed", {
      sessionId: "sess-2",
      gameId: "game-1",
      messageIndex: 5,
      turnInProgress: false,
    });
    await vi.advanceTimersByTimeAsync(0);

    expect(game.isStreaming.value).toBe(false);
    expect(latest().sentTypes()).toContain("loadGame");
  });

  it("records how the adventure ended, and forgets it with the game", async () => {
    const game = await startedGame();
    expect(game.gameOutcome.value).toBeNull();

    latest().receive("gameEnded", { messageIndex: 4, outcome: "completed" });
    expect(game.gameOutcome.value).toBe("completed");

    game.clearMessages();
    expect(game.gameOutcome.value).toBeNull();
  });

  it("tells the player the game was not saved without ending the turn they have just sent", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");
    latest().receive("saveFailed", { reason: "The game could not be saved." });

    expect(game.messages.value.at(-1)?.text).toBe("The game could not be saved.");
    expect(game.errorMessage.value).toBe("The game could not be saved.");
    expect(game.errorSnackbar.value).toBe(true);
    expect(game.awaitingResponse.value).toBe(true);

    latest().receive("textChunk", { text: "You walk north.", chunkNumber: 1 });
    expect(game.messages.value.find((m) => m.isStreaming)?.text).toBe("You walk north.");
  });

  it("stops playing and resuming a session another tab took over, until the player takes it back", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");
    latest().receive("sessionTakenOver", { sessionId: "sess-1", gameId: "game-1" });

    expect(game.sessionTakenOver.value).toBe(true);
    expect(game.isStreaming.value).toBe(false);
    expect(game.gameId.value).toBe("game-1");

    // Commands are not sent, and a reconnection does not take the session back
    const sentBefore = latest().sent.length;
    await game.sendCommand("look");
    await game.sendAudioCommand("YXVkaW8=");
    expect(latest().sent).toHaveLength(sentBefore);
    latest().drop();
    await reconnect();
    await vi.advanceTimersByTimeAsync(0);
    expect(latest().sentTypes()).not.toContain("resumeSession");

    // Taking it back loads the game again, with the features it had
    game.takeBackSession();
    await vi.advanceTimersByTimeAsync(0);
    expect(game.sessionTakenOver.value).toBe(false);
    expect(latest().sentMessages()).toContainEqual({
      type: "loadGame",
      gameId: "game-1",
      tts: false,
      stt: true,
      music: false,
      image: true,
    });
    latest().receive("gameLoaded", {
      ...flags,
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 4,
      conversation: [],
    });
    expect(game.sessionTakenOver.value).toBe(false);
    expect(game.sessionId.value).toBe("sess-1");
  });

  it("ignores a takeover notice for a session it no longer plays", async () => {
    const game = await startedGame();
    latest().receive("sessionTakenOver", { sessionId: "sess-old", gameId: "game-0" });
    expect(game.sessionTakenOver.value).toBe(false);
    expect(game.sessionId.value).toBe("sess-1");
  });

  describe("after the server restarted", () => {
    /** A command typed while offline reaches a server that no longer has the session. */
    async function commandToExpiredSession() {
      const game = await startedGame();
      latest().drop();
      const sending = game.sendCommand("look");
      latest().open();
      await sending;
      expect(latest().sentTypes()).toEqual(["resumeSession", "streamCommand"]);
      latest().receive("error", { error: "Session expired", details: SESSION_EXPIRED });
      latest().receive("error", { error: "No active session" });
      await vi.advanceTimersByTimeAsync(0); // the reload is sent asynchronously
      return game;
    }

    it("reloads the game and sends the unanswered command again, without failing the load", async () => {
      const game = await commandToExpiredSession();
      expect(game.loadFailed.value).toBeNull();
      expect(game.messages.value.map((m) => m.text)).not.toContain("Error: No active session");
      expect(latest().sentTypes()).toEqual(["resumeSession", "streamCommand", "loadGame"]);

      latest().receive("gameLoaded", {
        ...flags,
        sessionId: "sess-2",
        gameId: "game-1",
        messageIndex: 2,
        conversation: [{ role: "assistant", content: "You are in a cave." }],
      });
      await vi.advanceTimersByTimeAsync(0); // the command is sent again asynchronously
      expect(latest().sentMessages().at(-1)).toMatchObject({
        type: "streamCommand",
        command: "look",
        imageGeneration: true,
      });
      expect(game.awaitingResponse.value).toBe(true);
      expect(game.messages.value.map((m) => m.text)).toEqual(["You are in a cave.", "look", ""]);
    });

    it("does not send the command again when the save shows it was played", async () => {
      const game = await commandToExpiredSession();
      latest().receive("gameLoaded", {
        ...flags,
        sessionId: "sess-2",
        gameId: "game-1",
        messageIndex: 4,
        conversation: [
          { role: "assistant", content: "You are in a cave." },
          { role: "user", content: "look" },
          { role: "assistant", content: "It is dark." },
        ],
      });
      await vi.advanceTimersByTimeAsync(0);
      expect(
        latest()
          .sentTypes()
          .filter((t) => t === "streamCommand")
      ).toHaveLength(1);
      expect(game.awaitingResponse.value).toBe(false);
    });

    it("takes only the load's own error for a failed load", async () => {
      const game = await commandToExpiredSession();
      latest().receive("error", { error: "Failed to load game", details: "Game not found" });
      expect(game.loadFailed.value).toBe("Failed to load game: Game not found");
    });
  });

  it("ends the turn with an error when the client gives up reconnecting", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");
    latest().drop();
    expect(game.connectionState.value).toBe("reconnecting");
    for (let attempt = 1; attempt <= 5; attempt++) {
      await vi.advanceTimersByTimeAsync(1_000 * attempt);
      latest().drop();
    }

    expect(game.connectionState.value).toBe("closed");
    expect(game.awaitingResponse.value).toBe(false);
    expect(game.isStreaming.value).toBe(false);
    expect(game.messages.value.at(-1)?.text).toBe("Error: Lost the connection to the server.");
    expect(game.errorSnackbar.value).toBe(true);
  });

  it("stops waiting for an answer that does not come, and shows it if it comes late", async () => {
    const game = await startedGame();
    await game.sendCommand("go north");
    await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS - 1_000);
    latest().receive("textChunk", { text: "You go ", chunkNumber: 1 }); // a word from the server restarts the wait
    await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS - 1_000);
    expect(game.awaitingResponse.value).toBe(true);

    await vi.advanceTimersByTimeAsync(1_000);
    expect(game.awaitingResponse.value).toBe(false);
    expect(game.messages.value.at(-1)?.text).toBe("Error: The server did not answer. Please try again.");

    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: false,
      hasMusic: false,
    });
    expect(game.messages.value.at(-1)?.text).toBe("You go north.");
  });

  describe("when an answer comes after its wait has ended and the next command is sent", () => {
    /** The id the page sent with its latest command. */
    const turnId = () => (latest().sentMessages().at(-1) as { turnId?: number }).turnId;
    const answer = (id: number | undefined, text: string, messageIndex: number) =>
      latest().receive("streamComplete", {
        text,
        messageIndex,
        totalChunks: 1,
        duration: 10,
        hasImage: false,
        hasMusic: false,
        turnId: id,
      });
    const texts = (game: Awaited<ReturnType<typeof startedGame>>) => game.messages.value.slice(1).map((m) => m.text);
    const NO_ANSWER = "Error: The server did not answer. Please try again.";

    /** Sends "go north", gives up on it, and sends the next command with `send`; returns both turns' ids. */
    async function secondCommand(send: (game: Awaited<ReturnType<typeof startedGame>>) => Promise<void>) {
      const game = await startedGame();
      await game.sendCommand("go north");
      const first = turnId();
      await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS);
      await send(game);
      return { game, first, second: turnId() };
    }

    it("shows the late answer whole above the new command, which is still waited for and streamed", async () => {
      const { game, first, second } = await secondCommand((g) => g.sendCommand("look"));
      latest().receive("textChunk", { text: "You go ", chunkNumber: 1, turnId: first });
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "look", ""]);
      answer(first, "You go north.", 4);
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "You go north.", "look", ""]);
      expect(game.awaitingResponse.value).toBe(true);
      expect(game.isStreaming.value).toBe(true);

      latest().receive("textChunk", { text: "It is ", chunkNumber: 1, turnId: second });
      expect(game.messages.value.at(-1)).toMatchObject({ text: "It is ", isStreaming: true });
      answer(second, "It is dark.", 6);
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "You go north.", "look", "It is dark."]);
      expect(game.awaitingResponse.value).toBe(false);
    });

    it("waits afresh for the current answer when the late one comes, and gives up on it if it does not", async () => {
      const { game, first } = await secondCommand((g) => g.sendCommand("look"));
      await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS - 1_000);
      answer(first, "You go north.", 4);
      await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS - 1_000);
      expect(game.awaitingResponse.value).toBe(true);
      await vi.advanceTimersByTimeAsync(1_000);
      expect(game.awaitingResponse.value).toBe(false);
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "You go north.", "look", NO_ANSWER]);
    });

    it("reports the late turn's error without ending the wait; an error of no turn ends it", async () => {
      const { game, first } = await secondCommand((g) => g.sendCommand("look"));
      latest().receive("error", { error: "Command failed", turnId: first });
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "Error: Command failed", "look", ""]);
      expect(game.errorMessage.value).toBe("Command failed");
      expect(game.awaitingResponse.value).toBe(true);

      latest().receive("error", { error: "Invalid message" });
      expect(game.awaitingResponse.value).toBe(false);
      expect(texts(game).at(-1)).toBe("Error: Invalid message");
    });

    it("keeps a late spoken command and its answer together, above the new command", async () => {
      const game = await startedGame();
      await game.sendAudioCommand("YXVkaW8=");
      const first = turnId();
      await vi.advanceTimersByTimeAsync(TURN_TIMEOUT_MS);
      await game.sendCommand("look");
      latest().receive("transcription", { text: "go north", turnId: first });
      answer(first, "You go north.", 4);
      expect(texts(game)).toEqual([NO_ANSWER, "go north", "You go north.", "look", ""]);

      // The command that is offered back if the connection is lost is the one being waited for
      latest().drop();
      await reconnect();
      latest().receive("sessionResumed", {
        sessionId: "sess-1",
        gameId: "game-1",
        messageIndex: 4,
        turnInProgress: false,
      });
      expect(game.offeredCommand.value).toBe("look");
    });

    it("shows the late answer before a new spoken command, whose words are not known yet", async () => {
      const { game, first, second } = await secondCommand((g) => g.sendAudioCommand("YXVkaW8="));
      answer(first, "You go north.", 4);
      expect(game.awaitingResponse.value).toBe(true);
      latest().receive("transcription", { text: "look", turnId: second });
      latest().receive("textChunk", { text: "It is ", chunkNumber: 1, turnId: second });
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "You go north.", "look", "It is "]);
    });

    it("does not speak the late answer over the current one", async () => {
      const { game, first, second } = await secondCommand((g) => g.sendCommand("look"));
      const narration = vi.fn();
      game.setPlayAudioNarrationCallback(narration);
      answer(first, "You go north.", 4);
      latest().receive("textChunk", { text: "It is ", chunkNumber: 1, turnId: second });
      latest().receive("narrationReady", { messageIndex: 4, audio: "bm9ydGg=" });
      answer(second, "It is dark.", 6);
      latest().receive("narrationReady", { messageIndex: 4, audio: "bm9ydGg=" });
      expect(narration).not.toHaveBeenCalled();
      latest().receive("narrationReady", { messageIndex: 6, audio: "bG9vaw==" });
      expect(narration).toHaveBeenCalledWith("bG9vaw==");
    });

    it("does not take the answer to a command sent before the page was reloaded for its own", async () => {
      await (await startedGame()).sendCommand("go north");
      const before = turnId();
      const game = await startedGame(); // a new page
      await game.sendCommand("look");
      expect(turnId()).not.toBe(before);
      answer(before, "You go north.", 4);
      expect(game.awaitingResponse.value).toBe(true);
      expect(texts(game)).toEqual(["You go north.", "look", ""]);
    });

    it("gives a command sent again an id of its own, so two answers to it are shown as two turns", async () => {
      const { game, first, second } = await secondCommand((g) => g.sendCommand("go north"));
      expect(second).not.toBe(first);
      answer(first, "You go north.", 4);
      answer(second, "You are already there.", 6);
      expect(texts(game)).toEqual(["go north", NO_ANSWER, "You go north.", "go north", "You are already there."]);
    });
  });

  it("ignores answers, pictures and music for a game the player has left", async () => {
    const game = await startedGame();
    const music = vi.fn();
    game.setPlayBackgroundMusicCallback(music);
    await game.sendCommand("go north");
    game.clearMessages();

    latest().receive("streamComplete", {
      text: "You go north.",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: true,
      hasMusic: true,
    });
    latest().receive("musicReady", { messageIndex: 4, mood: "calm", url: "/api/library/music/calm.mp3" });
    latest().receive("gameStarted", {
      ...flags,
      sessionId: "sess-9",
      gameId: "game-9",
      text: "Late.",
      messageIndex: 2,
      hasImage: false,
      hasMusic: false,
    });

    expect(game.messages.value).toEqual([]);
    expect(game.sessionId.value).toBeNull();
    expect(music).not.toHaveBeenCalled();
  });

  it("reports a game that cannot be started through startFailed", async () => {
    const game = await startedGame();
    game.clearMessages();
    const starting = game.startNewGame({ theme: caves });
    await starting;
    latest().receive("error", { error: "Failed to start game", details: "No outline" });
    expect(game.startFailed.value).toBe("Failed to start game: No outline");
    expect(game.messages.value).toEqual([]);
  });

  it("plays no music for a musicReady that carries no track", async () => {
    const game = await startedGame();
    const music = vi.fn();
    game.setPlayBackgroundMusicCallback(music);
    latest().receive("musicReady", { messageIndex: 2, mood: "calm" });
    expect(music).not.toHaveBeenCalled();
  });

  it("shows a picture that arrives for the latest answer of a loaded game", async () => {
    const game = useWebSocketGame();
    const loading = game.loadGame("game-1");
    latest().open();
    await loading;
    latest().receive("gameLoaded", {
      ...flags,
      sessionId: "sess-2",
      gameId: "game-1",
      messageIndex: 3,
      conversation: [
        { role: "user", content: "look" },
        { role: "assistant", content: "A hall." },
      ],
    });
    latest().receive("imageReady", { messageIndex: 3, url: "/pictures/hall.jpg" });
    expect(game.messages.value[1].image).toBe("/pictures/hall.jpg");
  });

  it("stops showing pictures as on their way after a reconnection", async () => {
    const game = await startedGame();
    latest().receive("streamComplete", {
      text: "A hall",
      messageIndex: 4,
      totalChunks: 1,
      duration: 10,
      hasImage: true,
      hasMusic: false,
    });
    expect(game.messages.value.at(-1)?.imageLoading).toBe(true);

    latest().drop();
    await reconnect();
    latest().receive("sessionResumed", {
      sessionId: "sess-1",
      gameId: "game-1",
      messageIndex: 4,
      turnInProgress: false,
    });
    expect(game.messages.value.at(-1)?.imageLoading).toBe(false);

    // A picture still being drawn is shown when it arrives
    latest().receive("imageReady", { messageIndex: 4, url: "/pictures/hall.jpg" });
    expect(game.messages.value.at(-1)?.image).toBe("/pictures/hall.jpg");
  });
});
