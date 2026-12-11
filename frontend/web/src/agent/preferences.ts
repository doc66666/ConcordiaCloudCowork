import { contextWindow } from "./context";
export interface ModelPreferences { baseUrl: string; model: string; apiKey: string; vision: boolean; contextWindowTokens?: number }
export const defaultPreferences: ModelPreferences = { baseUrl: "https://api.deepseek.com/v1", model: "deepseek-flash", apiKey: "", vision: false };
const key = (owner: string) => `ccw.agent-model.v1:${owner}`;
export function loadPreferences(owner: string): ModelPreferences {
  try {
    const value = JSON.parse(localStorage.getItem(key(owner)) ?? "null");
    if (value && [value.baseUrl, value.model, value.apiKey].every(v => typeof v === "string"))
      return { baseUrl: value.baseUrl, model: value.model, apiKey: value.apiKey, vision: value.vision === true,
        contextWindowTokens: contextWindow(value.contextWindowTokens) };
  } catch { /* Storage may be disabled; the panel remains usable in memory. */ }
  return { ...defaultPreferences };
}
export function savePreferences(owner: string, value: ModelPreferences) { localStorage.setItem(key(owner), JSON.stringify(value)); }
export function clearPreferences(owner: string) { localStorage.removeItem(key(owner)); }
