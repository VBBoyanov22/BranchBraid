import { defineConfig, loadEnv } from "vite";

export default defineConfig(({ mode }) => {
  const { BRANCHBRAID_API_ORIGIN = "http://127.0.0.1:8080" } = loadEnv(mode, ".", "BRANCHBRAID_");
  const proxy = { "^/project-setup$": BRANCHBRAID_API_ORIGIN, "/v1": BRANCHBRAID_API_ORIGIN, "/mcp": BRANCHBRAID_API_ORIGIN };
  return { server: { proxy }, preview: { proxy } };
});
