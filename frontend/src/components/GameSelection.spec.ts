// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises } from "@vue/test-utils";
import GameSelection from "./GameSelection.vue";
import { mountWithVuetify } from "@/test/mountWithVuetify";
import { deleteJson, getJson } from "@/services/http";
import type { AdventureSummary, FeatureFlags, SavedGameSummary } from "@/types/api";

vi.mock("@/services/http");

const flags: FeatureFlags = {
  llm: { provider: "anthropic", available: true },
  image: { enabled: true, provider: "dalle", available: true },
  music: { enabled: false, available: false },
  tts: { enabled: true, available: false },
  stt: { enabled: true, available: true },
};

const game = (gameId: string, title: string): SavedGameSummary => ({
  gameId,
  title,
  theme: "Underground Realm",
  artStyle: "pixel",
  createdAt: Date.now(),
  lastPlayed: Date.now(),
  totalPlayTime: 0,
});

const lostMine: AdventureSummary = {
  id: "the-lost-mine",
  title: "The Lost Mine",
  tagline: "Something stirs below",
  mainQuest: "Find the mine",
  theme: "Underground Realm",
  artStyle: "pixel",
  locations: 8,
  images: 3,
};

async function mountSelection(games: SavedGameSummary[], adventures: AdventureSummary[] = []) {
  vi.mocked(getJson).mockImplementation(async (url: string) =>
    url === "/api/games"
      ? { status: "success", games }
      : url === "/api/adventures"
        ? { status: "success", adventures }
        : flags
  );
  const wrapper = mountWithVuetify(GameSelection);
  await flushPromises();
  return wrapper;
}

describe("GameSelection", () => {
  beforeEach(() => {
    vi.spyOn(console, "error").mockImplementation(() => {});
  });

  afterEach(() => {
    vi.resetAllMocks();
    vi.restoreAllMocks();
  });

  it("lists saved games by title", async () => {
    const wrapper = await mountSelection([game("g1", "The Lost Mine"), game("g2", "")]);
    expect(wrapper.findAll(".game-card .game-title").map((t) => t.text())).toEqual([
      "The Lost Mine",
      "Untitled Adventure",
    ]);
  });

  it("offers the library's ready-made adventures, and plays the one chosen", async () => {
    const wrapper = await mountSelection([], [lostMine]);
    const card = wrapper.find(".adventure-card");
    expect(card.find(".game-title").text()).toBe("The Lost Mine");
    expect(card.text()).toContain("8 locations");
    expect(card.text()).toContain("3/8 pictured");

    await card.trigger("click");
    expect(wrapper.emitted("play-adventure")).toEqual([[lostMine]]);
  });

  it("shows no ready-made section when the library is empty", async () => {
    const wrapper = await mountSelection([]);
    expect(wrapper.find(".ready-made-section").exists()).toBe(false);
  });

  it.each(["network failure", "server refusal"])("recovers the ready-made adventures after a %s", async (failure) => {
    vi.spyOn(console, "warn").mockImplementation(() => {});
    let libraryRequests = 0;
    vi.mocked(getJson).mockImplementation(async (url: string) => {
      if (url === "/api/games") return { status: "success", games: [game("g1", "My saved game")] };
      if (url !== "/api/adventures") return flags;
      libraryRequests += 1;
      if (libraryRequests > 1) return { status: "success", adventures: [lostMine] };
      if (failure === "network failure") throw new Error("Network Error");
      return { status: "error", message: "Library unavailable" };
    });

    const wrapper = mountWithVuetify(GameSelection);
    await flushPromises();

    expect(wrapper.get('.adventures-error[role="alert"]').text()).toContain("Could not fetch ready-made adventures.");
    expect(wrapper.find(".game-card .game-title").text()).toBe("My saved game");

    await wrapper.get(".adventures-error button").trigger("click");
    await flushPromises();

    expect(wrapper.find(".adventures-error").exists()).toBe(false);
    expect(wrapper.get(".adventure-card .game-title").text()).toBe("The Lost Mine");
    expect(vi.mocked(getJson).mock.calls.filter(([url]) => url === "/api/games")).toHaveLength(1);
  });

  it("shows the server's capabilities", async () => {
    const wrapper = await mountSelection([]);
    const text = wrapper.find(".capabilities").text();
    expect(text).toContain("LLM: anthropic");
    expect(text).toContain("Images: dalle");
    expect(text).toContain("Music: Disabled");
    expect(text).toContain("TTS: Unavailable");
    expect(text).toContain("STT: Enabled");
  });

  it("asks to load a game from the card or its Continue button", async () => {
    const wrapper = await mountSelection([game("g1", "The Lost Mine")]);
    await wrapper.find(".game-card").trigger("click");
    await wrapper.find(".game-card .v-card-actions button").trigger("click");
    expect(wrapper.emitted("load-game")).toEqual([["g1"], ["g1"]]);
  });

  it("says when the saved games cannot be fetched, rather than that there are none, and tries again", async () => {
    vi.mocked(getJson).mockImplementation(async (url: string) => {
      if (url === "/api/games") throw new Error("Network Error");
      return url === "/api/adventures" ? { status: "success", adventures: [] } : flags;
    });
    const wrapper = mountWithVuetify(GameSelection);
    await flushPromises();
    expect(wrapper.find(".games-error").exists()).toBe(true);
    expect(wrapper.find(".no-games").exists()).toBe(false);

    vi.mocked(getJson).mockResolvedValue({ status: "success", games: [game("g1", "The Lost Mine")] });
    await wrapper.find(".retry-games").trigger("click");
    await flushPromises();
    expect(wrapper.find(".games-error").exists()).toBe(false);
    expect(wrapper.find(".game-card .game-title").text()).toBe("The Lost Mine");
  });

  it("deletes a saved game, and says so when it could not", async () => {
    vi.stubGlobal("visualViewport", new EventTarget());
    const wrapper = await mountSelection([game("g1", "The Lost Mine"), game("g2", "The Deep")]);
    const vm = wrapper.vm as unknown as {
      confirmDelete: (g: SavedGameSummary) => void;
      deleteGame: () => Promise<void>;
      errorSnackbar: boolean;
      errorMessage: string;
    };

    vi.mocked(deleteJson).mockResolvedValueOnce({ status: "error", error: "Disk full" });
    vm.confirmDelete(game("g1", "The Lost Mine"));
    await vm.deleteGame();
    await flushPromises();
    expect(vm.errorSnackbar).toBe(true);
    expect(vm.errorMessage).toContain("Failed to delete");
    expect(wrapper.findAll(".game-card")).toHaveLength(2);

    vi.mocked(deleteJson).mockResolvedValueOnce({ status: "success", message: "Game deleted: g1" });
    await vm.deleteGame();
    await flushPromises();
    expect(deleteJson).toHaveBeenLastCalledWith("/api/game/g1");
    expect(wrapper.findAll(".game-card .game-title").map((t) => t.text())).toEqual(["The Deep"]);
    vi.unstubAllGlobals();
  });

  it("takes a game off the list when it will be deleted once its turn ends, and keeps it if the request fails", async () => {
    vi.stubGlobal("visualViewport", new EventTarget());
    const wrapper = await mountSelection([game("g1", "The Lost Mine"), game("g2", "The Deep")]);
    const vm = wrapper.vm as unknown as {
      confirmDelete: (g: SavedGameSummary) => void;
      deleteGame: () => Promise<void>;
      deleteDialog: boolean;
      errorSnackbar: boolean;
    };

    vi.mocked(deleteJson).mockResolvedValueOnce({ status: "pending", message: "It will be deleted." });
    vm.confirmDelete(game("g1", "The Lost Mine"));
    await vm.deleteGame();
    await flushPromises();
    expect(vm.errorSnackbar).toBe(false);
    expect(vm.deleteDialog).toBe(false);
    expect(wrapper.findAll(".game-card .game-title").map((t) => t.text())).toEqual(["The Deep"]);

    vi.mocked(deleteJson).mockRejectedValueOnce(new Error("Network Error"));
    vm.confirmDelete(game("g2", "The Deep"));
    await vm.deleteGame();
    await flushPromises();
    expect(vm.errorSnackbar).toBe(true);
    expect(wrapper.findAll(".game-card .game-title").map((t) => t.text())).toEqual(["The Deep"]);
    vi.unstubAllGlobals();
  });

  it("leaves the dialog alone when a delete is answered after it was opened for another game", async () => {
    vi.stubGlobal("visualViewport", new EventTarget());
    const games = [game("g1", "The Lost Mine"), game("g2", "The Deep"), game("g3", "The Tower")];
    const wrapper = await mountSelection(games);
    const vm = wrapper.vm as unknown as {
      confirmDelete: (g: SavedGameSummary) => void;
      deleteGame: () => Promise<void>;
      deleteDialog: boolean;
      gameToDelete: SavedGameSummary | null;
      errorMessage: string;
    };
    const titles = () => wrapper.findAll(".game-card .game-title").map((t) => t.text());

    let fail: (e: Error) => void = () => {};
    vi.mocked(deleteJson).mockReturnValueOnce(new Promise((_, reject) => (fail = reject)));
    vm.confirmDelete(games[1]);
    const deletion = vm.deleteGame();
    await flushPromises();
    // Gone at once, so it cannot be deleted twice or played meanwhile; a second click on Delete does nothing
    expect(vm.deleteDialog).toBe(false);
    expect(titles()).toEqual(["The Lost Mine", "The Tower"]);
    await vm.deleteGame();
    expect(deleteJson).toHaveBeenCalledTimes(1);

    vm.confirmDelete(games[0]);
    fail(new Error("Network Error"));
    await deletion;
    await flushPromises();
    expect(vm.deleteDialog).toBe(true);
    expect(vm.gameToDelete?.gameId).toBe("g1");
    expect(vm.errorMessage).toContain("The Deep");
    expect(titles()).toEqual(["The Lost Mine", "The Deep", "The Tower"]);
    vi.unstubAllGlobals();
  });

  it("asks to start a new game", async () => {
    const wrapper = await mountSelection([]);
    await wrapper.find(".new-game-button").trigger("click");
    expect(wrapper.emitted("start-new-game")).toHaveLength(1);
    expect(wrapper.find(".no-games").exists()).toBe(true);
  });
});
