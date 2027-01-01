/** VPN stock in the administration: checks for the upload and texts for the card. Same limits as server/bcc/routes_vpn.py. */
export const POOL_MAX = 20;
export const FILE_MAX = 4000;

/** Error text for the chosen files, or null if they may be sent. */
export function checkPoolFiles(files: { name: string; size: number }[]): string | null {
  if (files.length === 0) return "Please choose at least one .conf file.";
  if (files.length > POOL_MAX) return `At most ${POOL_MAX} files at once.`;
  const big = files.find((f) => f.size > FILE_MAX);
  return big ? `“${big.name}” is too big, this is not a WireGuard file.` : null;
}

/** Head line of the card: how many are left; warn when 2 or fewer. */
export function stockInfo(left: number): { text: string; warn: boolean } {
  return { text: left === 0 ? "Stock: empty" : `Stock: ${left} free`, warn: left <= 2 };
}

/** Who a profile belongs to, shown next to its name. */
export function whoText(p: { user: string | null; pool: boolean }): string {
  if (p.user === null) return "Stock";
  return p.pool ? `→ ${p.user}` : p.user;
}
