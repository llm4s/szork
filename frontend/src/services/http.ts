/** JSON calls to the HTTP API. Each rejects when the server cannot be reached, or answers an error status or no JSON. */

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  const response = await fetch(url, init);
  if (!response.ok) throw new Error(`Request failed with status code ${response.status}`);
  return response.json().catch((cause) => {
    throw new Error("The server's answer could not be read", { cause });
  });
}

/** `timeout` is in milliseconds; without one the call waits as long as the answer takes. */
export const getJson = <T>(url: string, timeout?: number) =>
  requestJson<T>(url, timeout === undefined ? undefined : { signal: AbortSignal.timeout(timeout) });

/** The server refuses a POST that is not declared as JSON. */
export const postJson = <T>(url: string, body: unknown) =>
  requestJson<T>(url, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });

export const deleteJson = <T>(url: string) => requestJson<T>(url, { method: "DELETE" });
