export class ApiError extends Error {
  constructor(message, status, code) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
  }
}

export function workspaceApi(apiBase, loginUrl, message) {
  let csrfToken = null;

  function authHeaders() {
    return { Accept: "application/json" };
  }

  async function fetchCsrf() {
    const response = await fetch(apiBase + "/auth/csrf", {
      method: "GET",
      credentials: "same-origin",
      headers: authHeaders(),
    });
    const result = await response.json().catch(() => null);
    if (!response.ok || !result?.token) {
      throw new ApiError(result?.message || message("error.secure_session"), response.status);
    }
    csrfToken = result.token;
  }

  return async function api(path, options = {}) {
    const method = (options.method || "GET").toUpperCase();
    const headers = new Headers(authHeaders());
    let body = options.body;

    if (body && !(body instanceof FormData) && typeof body !== "string") {
      body = JSON.stringify(body);
      headers.set("Content-Type", "application/json");
    } else if (typeof body === "string") {
      headers.set("Content-Type", "application/json");
    }

    if (!["GET", "HEAD", "OPTIONS"].includes(method)) {
      if (!csrfToken) {
        await fetchCsrf();
      }
      headers.set("X-CSRF-TOKEN", csrfToken);
    }

    const response = await fetch(apiBase + path, {
      method,
      credentials: "same-origin",
      headers,
      body,
    });

    let payload = null;
    if (response.status !== 204) {
      const text = await response.text();
      if (text) {
        try {
          payload = JSON.parse(text);
        } catch {
          payload = text;
        }
      }
    }

    if (!response.ok) {
      if (response.status === 401) {
        window.location.assign(loginUrl);
      }
      throw new ApiError(
        payload?.message || message("error.request_failed"),
        response.status,
        payload?.code,
      );
    }
    return payload;
  };
}
