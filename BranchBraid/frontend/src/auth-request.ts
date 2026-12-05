export async function postWithCsrf(path: string, data?: URLSearchParams | FormData) {
  return requestWithCsrf(path, "POST", data);
}

export async function requestWithCsrf(path: string, method: "POST" | "DELETE", data?: URLSearchParams | FormData) {
  const csrf = await fetch("/v1/auth/csrf", { cache: "no-store" });
  if (!csrf.ok) throw new Error("Could not start request");
  const { headerName, token } = await csrf.json();
  return fetch(path, {
    method,
    headers: { [headerName]: token },
    body: data,
  });
}
