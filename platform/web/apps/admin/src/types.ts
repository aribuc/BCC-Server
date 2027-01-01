export interface DiskPart { path: string; label: string; total: number; used: number; free: number; percent: number }
/** missing = broken or unplugged disks, syncing = percent while the disks are brought in line */
export interface Raid { level: string; disks: number; missing: number; syncing: number | null }
/** One real disk, or the disks of a RAID together. mounted = false: it belongs to this server but is not connected. */
export interface Disk { id: string; name: string; mounted: boolean; raid: Raid | null; parts: DiskPart[] }
export interface Backup { last_run?: number; last_ok?: number | null; result?: string; message?: string; duration?: number; original_size?: number | null; compressed_size?: number | null; versions?: number | null; oldest?: string | null; disk_total?: number; disk_used?: number }
export interface Service { id: string; label: string; state: string }
export interface Container { name: string; image: string; state: string; status: string }
export interface Smart { device: string; model: string | null; size: string | null; passed: boolean | null; temperature: number | null; power_on_hours: number | null; wear_percent: number | null }
export interface Sample { t: number; cpu: number; mem: number; temp: number | null; rx: number; tx: number; power?: number | null }

export interface Status {
  time: number;
  hostname: string;
  uptime: number;
  cpu: { percent: number; cores: number; load: [number, number, number] };
  memory: { total: number; used: number; percent: number; swap_used: number; swap_total: number };
  temps: { cpu: number | null; nvme: number | null; board: number | null };
  power?: { cpu_watts: number | null; cpu_today_wh: number; available: boolean };
  disks: Disk[];
  services: Service[] | { error: string };
  containers: Container[] | { error: string } | null;
  smart: Smart[] | { error: string } | null;
  updates: { pending: number; reboot_required: boolean } | { error: string };
  problems: string[];
  backup?: Backup | null;
  backup_disk: boolean;
  samba: boolean;
  container_updates?: { time: number; services: { service: string; result: string; detail: string }[] } | null;
  history: Sample[];
}

export interface LogEntry { ts: number; unit: string; priority: number; message: string }
export interface UserRow { name: string; created_at: number; last_login: number | null; size: number; network_drive?: boolean; kind?: "person" | "device"; folder?: string | null; share?: string | null }
export interface SecurityInfo {
  login_locks: { ip: string; seconds_left: number }[];
  bans: Record<string, string[]>;
  events: { ts: number; kind: string; user: string | null; ip: string | null; detail: string }[];
}

export const isList = <T,>(x: unknown): x is T[] => Array.isArray(x);
