/* "Bearbeitung kopieren": the copied tone/colour/filter, only in memory (never stored), shared by the viewer, editor and grid. */
import { useSyncExternalStore } from "react";
import type { Recipe } from "./recipe";

let current: Recipe | null = null;
const subs = new Set<() => void>();

export const copiedEdit = (): Recipe | null => current;

export function setCopiedEdit(r: Recipe | null): void {
  current = r;
  subs.forEach((f) => f());
}

export function useCopiedEdit(): Recipe | null {
  return useSyncExternalStore((f) => { subs.add(f); return () => { subs.delete(f); }; }, () => current);
}
