import { afterEach, describe, expect, it, vi } from "vitest";
import { deleteJson, getJson, postJson } from "./http";

describe("http", () => {
  const fetch = vi.fn<typeof globalThis.fetch>();
  const answer = (body: string, status = 200) => {
    vi.stubGlobal("fetch", fetch);
    fetch.mockResolvedValueOnce(new Response(body, { status }));
  };

  afterEach(() => {
    vi.unstubAllGlobals();
    fetch.mockReset();
  });

  it("gets and deletes, returning the parsed JSON", async () => {
    answer('{"status":"success"}');
    expect(await getJson("/api/games")).toEqual({ status: "success" });
    expect(fetch).toHaveBeenLastCalledWith("/api/games", undefined);

    answer('{"status":"pending"}');
    expect(await deleteJson("/api/game/g1")).toEqual({ status: "pending" });
    expect(fetch).toHaveBeenLastCalledWith("/api/game/g1", { method: "DELETE" });
  });

  it("posts a JSON body, declared as JSON and with no timeout", async () => {
    answer('{"valid":true}');
    expect(await postJson("/api/game/validate-theme", { theme: "caves" })).toEqual({ valid: true });
    expect(fetch).toHaveBeenLastCalledWith("/api/game/validate-theme", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: '{"theme":"caves"}',
    });
  });

  it("rejects an error status, even with a JSON body", async () => {
    answer('{"status":"success"}', 502);
    await expect(getJson("/api/games")).rejects.toThrow("Request failed with status code 502");
  });

  it("rejects an answer that is not JSON, such as a page from a proxy", async () => {
    answer("<!DOCTYPE html>");
    await expect(getJson("/api/games")).rejects.toThrow("The server's answer could not be read");
  });

  it("gives up after the timeout, if it has one", async () => {
    vi.stubGlobal("fetch", fetch);
    fetch.mockImplementationOnce(
      (_, init) =>
        new Promise((_, reject) => init!.signal!.addEventListener("abort", () => reject(init!.signal!.reason)))
    );
    await expect(getJson("/api/feature-flags", 10)).rejects.toMatchObject({ name: "TimeoutError" });
  });
});
