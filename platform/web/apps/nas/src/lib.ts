/** by = who uploaded/created it via website or app (or the family device for its folder) */
export interface Item { name: string; type: "dir" | "file"; size: number | null; mtime: number; mime: string | null; path?: string; by?: string }
export interface Listing { path: string; items: Item[] }
export interface TrashItem { id: string; name: string; from: string; deleted_at: number; type: "dir" | "file"; size: number | null; purge_at: number }
/** quota = equal part of the disk per person (+ one for the family folder), changes when people are added/removed */
export interface Usage { own: number; disk_total: number; disk_free: number; quota: number; used: number; family_quota: number; family_used: number; parts: number }

export const join = (dir: string, name: string) => (dir ? `${dir}/${name}` : name);
export const parent = (p: string) => p.split("/").slice(0, -1).join("/");
export const q = (p: string) => encodeURIComponent(p);
/** URL path for a folder in the app: /files/Urlaub/2025 */
export const folderRoute = (p: string) => `/files${p ? "/" + p.split("/").map(encodeURIComponent).join("/") : ""}`;

export type Kind = "folder" | "image" | "video" | "audio" | "pdf" | "office" | "table" | "text" | "archive" | "file";
export function kindOf(item: Pick<Item, "type" | "mime" | "name">): Kind {
  if (item.type === "dir") return "folder";
  const m = item.mime ?? "";
  const n = item.name.toLowerCase();
  if (m.startsWith("image/") || /\.(heic|heif|hif|avif|tiff?|webp)$/.test(n)) return "image";
  if (m.startsWith("video/") || /\.(mkv|mts|m2ts|3gp|avi|divx)$/.test(n)) return "video";
  if (m.startsWith("audio/")) return "audio";
  if (m === "application/pdf") return "pdf";
  if (/\.(csv|tsv)$/.test(n)) return "table";
  if (/\.(docx?|odt|rtf|xlsx?|ods|pptx?|odp)$/.test(n)) return "office";
  if (m.startsWith("text/") || /\.(md|json|log|txt|ini|conf|ya?ml)$/.test(n)) return "text";
  if (/zip|tar|rar|7z|gzip/.test(m)) return "archive";
  return "file";
}
/** Server-made previews: big JPEG (pictures), PDF (office), JSON table (CSV). */
export const previewable = (k: Kind) => ["image", "video", "audio", "pdf", "office", "table", "text"].includes(k);
