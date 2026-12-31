/** VPN stock (Vorrat) in the Verwaltung: checks for the upload and texts for the card. Same limits as server/bcc/routes_vpn.py. */
export const POOL_MAX = 20;
export const FILE_MAX = 4000;

/** Error text for the chosen files, or null if they may be sent. */
export function checkPoolFiles(files: { name: string; size: number }[]): string | null {
  if (files.length === 0) return "Bitte mindestens eine .conf-Datei wählen.";
  if (files.length > POOL_MAX) return `Höchstens ${POOL_MAX} Dateien auf einmal.`;
  const big = files.find((f) => f.size > FILE_MAX);
  return big ? `„${big.name}“ ist zu groß – das ist keine WireGuard-Datei.` : null;
}

/** Head line of the card: how many are left; warn when 2 or fewer. */
export function stockInfo(left: number): { text: string; warn: boolean } {
  return { text: left === 0 ? "Vorrat: leer" : `Vorrat: ${left} frei`, warn: left <= 2 };
}

/** Who a profile belongs to, shown next to its name. */
export function whoText(p: { user: string | null; pool: boolean }): string {
  if (p.user === null) return "Vorrat";
  return p.pool ? `→ ${p.user}` : p.user;
}
