import { z } from "zod";

export const ROOT = "nokaController/v1";
export const deviceIdSchema = z.string().trim().regex(/^[A-Za-z0-9_-]{10,128}$/);
export const packageSchema = z
  .string()
  .regex(/^([A-Za-z][A-Za-z0-9_]*\.)*[A-Za-z0-9_]*(?:noka|roblox|arceus)[A-Za-z0-9_]*(\.[A-Za-z0-9_]+)*$/i)
  .max(160);
export const placeIdSchema = z.string().trim().regex(/^\d{0,20}$/);
export const jobIdSchema = z.string().trim().regex(/^[A-Za-z0-9-]{0,64}$/);
export const lockedTargetIdSchema = z.string().trim().regex(/^[A-Za-z0-9_-]{1,64}$/);

export const rejoinConfigSchema = z.object({
  enabled: z.boolean(),
  placeId: placeIdSchema,
  jobId: jobIdSchema,
  checkIntervalSec: z.number().int().min(3).max(60),
  delayAfterLaunchSec: z.number().int().min(0).max(120),
  delayBetweenClonesSec: z.number().int().min(0).max(60),
  bootGraceSec: z.number().int().min(10).max(300),
  windowGraceSec: z.number().int().min(10).max(300),
  disconnectConfirmSec: z.number().int().min(2).max(60),
  networkTimeoutSec: z.number().int().min(0).max(300),
  maxRejoinIntervalSec: z.number().int().min(30).max(900),
  retryAttempts: z.number().int().min(0).max(50),
  backoffSec: z.number().int().min(5).max(120),
  teleportDetection: z.boolean(),
  teleportGraceSec: z.number().int().min(10).max(300),
  rejoinOnCrash: z.boolean(),
  detectDisconnectUi: z.boolean(),
  maxRamMb: z.number().int().min(0).max(4096),
}).strict();

export const profileSchema = z.object({
  package: packageSchema,
  label: z.string().trim().min(1).max(60),
  username: z.string().trim().max(80),
  slot: z.number().int().min(1).max(36),
  enabled: z.boolean(),
  autoReopen: z.boolean().optional(),
  placeId: placeIdSchema.optional(),
  jobId: jobIdSchema.optional(),
}).strict();

export const commandSchema = z.discriminatedUnion("action", [
  z.object({ action: z.literal("scan") }).strict(),
  z.object({ action: z.literal("open_all") }).strict(),
  z.object({ action: z.literal("rejoin_all"), force: z.boolean().optional() }).strict(),
  z.object({ action: z.literal("close_all") }).strict(),
  z.object({ action: z.literal("status"), force: z.boolean().optional() }).strict(),
  z.object({ action: z.literal("set_watch"), enabled: z.boolean() }).strict(),
  z.object({ action: z.literal("set_rejoin_config"), config: rejoinConfigSchema }).strict(),
  z.object({ action: z.literal("profile"), profile: profileSchema }).strict(),
  z.object({ action: z.literal("open"), package: packageSchema }).strict(),
  z.object({ action: z.literal("close"), package: packageSchema }).strict(),
  z.object({ action: z.literal("rejoin"), package: packageSchema, force: z.boolean().optional() }).strict(),
  z.object({ action: z.literal("remove_profile"), package: packageSchema }).strict(),
  z.object({ action: z.literal("restore_profiles") }).strict(),
  z.object({ action: z.literal("fullscreen"), package: packageSchema }).strict(),
  z.object({ action: z.literal("minimize"), package: packageSchema }).strict(),
  z.object({ action: z.literal("minimize_all") }).strict(),
  z.object({ action: z.literal("retile") }).strict(),
  z.object({ action: z.literal("trim_ram"), force: z.boolean().optional(), enabled: z.boolean().optional() }).strict(),
  z.object({
    action: z.literal("optimize_ram"),
    fpsCap: z.number().int().min(0).max(120),
    lowGraphics: z.boolean(),
  }).strict(),
  z.object({
    action: z.literal("grid"),
    rows: z.number().int().min(1).max(6),
    cols: z.number().int().min(1).max(6),
    gap: z.number().int().min(0).max(40),
    top: z.number().int().min(0).max(250),
    bottom: z.number().int().min(0).max(250),
    smart: z.boolean().optional(),
  }).strict(),
  z.object({ action: z.literal("enable_freeform") }).strict(),
  z.object({ action: z.literal("restore_windowing") }).strict(),
  z.object({
    action: z.literal("set_accounts"),
    sealed: z.object({
      key: z.string().regex(/^[A-Za-z0-9+/=]+$/).max(1024),
      iv: z.string().regex(/^[A-Za-z0-9+/=]+$/).max(32),
      data: z.string().regex(/^[A-Za-z0-9+/=]+$/).max(180000),
    }).strict(),
  }).strict(),
  z.object({ action: z.literal("login_all") }).strict(),
  z.object({ action: z.literal("login"), package: packageSchema }).strict(),
  z.object({ action: z.literal("fill_login"), package: packageSchema }).strict(),
  z.object({ action: z.literal("fill_login_all") }).strict(),
  z.object({
    action: z.literal("manage_locked"),
    targetId: lockedTargetIdSchema.optional(),
    force: z.boolean().optional(),
  }).strict(),
  z.object({
    action: z.literal("add_spares"),
    sealed: z.object({
      key: z.string().regex(/^[A-Za-z0-9+/=]+$/).max(1024),
      iv: z.string().regex(/^[A-Za-z0-9+/=]+$/).max(32),
      data: z.string().regex(/^[A-Za-z0-9+/=]+$/).max(180000),
    }).strict(),
    enabled: z.boolean().optional(),
    force: z.boolean().optional(),
  }).strict(),
  z.object({ action: z.literal("check_spares") }).strict(),
  z.object({
    action: z.literal("replace_from_spares"),
    package: packageSchema.optional(),
    force: z.boolean().optional(),
  }).strict(),
  z.object({
    action: z.literal("manage_spares"),
    targetId: lockedTargetIdSchema.optional(),
    enabled: z.boolean().optional(),
    force: z.boolean().optional(),
  }).strict(),
  z.object({ action: z.literal("self_update") }).strict(),
]);

export type LockedAccount = {
  id: string;
  username: string;
  lastPackage: string;
  lastLabel: string;
  reason: string;
  detectedAt: number;
};

export type SpareAccount = {
  id: string;
  username: string;
  hasPassword: boolean;
  hasCookie: boolean;
  status: "unverified" | "valid" | "invalid";
  statusMessage?: string;
  addedAt: number;
  checkedAt?: number;
};

export type RejoinConfig = z.infer<typeof rejoinConfigSchema>;
export type Command = z.infer<typeof commandSchema>;
export type HealthState =
  | "running"
  | "booting"
  | "crashed"
  | "window_closed"
  | "disconnected"
  | "teleporting"
  | "auth_required"
  | "paused_retries"
  | "stopped";

export type Profile = z.infer<typeof profileSchema> & {
  running?: boolean;
  error?: string;
  taskId?: number;
  hasAccount?: boolean;
  hasPassword?: boolean;
  hasCookie?: boolean;
  loginMessage?: string;
  cookieStatus?: "valid" | "invalid" | "unverified";
  sqliteStatus?: "written" | "failed" | "none";
  appStatus?: "running" | "stopped";
  loginStatus?: "unverified_ingame" | "logged_in" | "logged_out" | "manual_verification_required" | "locked";
  healthState?: HealthState;
  healthMessage?: string;
  retryCount?: number;
  lastRejoinAt?: number;
  ramMb?: number;
  inGameOnline?: boolean;
};

export type Result = {
  id: string;
  action: string;
  status: "queued" | "running" | "succeeded" | "failed";
  createdAt: number;
  finishedAt?: number;
  message?: string;
};

export type Device = {
  id: string;
  meta: { name: string; ownerUid: string; pairedAt?: number };
  telemetry?: {
    lastSeen: number;
    model: string;
    android: string;
    appVersion?: string;
    buildCode?: number;
    watch: boolean;
    excludedCount?: number;
    accessibilityEnabled?: boolean;
    memory?: {
      totalMb: number;
      availMb: number;
      usedMb: number;
      swapTotalMb?: number;
      swapFreeMb?: number;
      cpuCores?: number;
      load1m?: number;
      lowMemory?: boolean;
      appRamMb?: number;
    };
    rejoinConfig?: RejoinConfig;
    optimization?: {
      fpsCap: number;
      lowGraphics: boolean;
      updatedAt?: number;
    };
    streamConnected?: boolean;
    profiles?: Record<string, Profile>;
    lockedAccounts?: LockedAccount[];
    spareAccounts?: SpareAccount[];
    autoReplaceLocked?: boolean;
    grid?: { rows: number; cols: number };
    freeform?: boolean;
    error?: string;
    publicKey?: JsonWebKey;
  };
  results?: Record<string, Result>;
};

export const DEFAULT_REJOIN_CONFIG: RejoinConfig = {
  enabled: true,
  placeId: "",
  jobId: "",
  checkIntervalSec: 15,
  delayAfterLaunchSec: 10,
  delayBetweenClonesSec: 15,
  bootGraceSec: 150,
  windowGraceSec: 90,
  disconnectConfirmSec: 10,
  networkTimeoutSec: 0,
  maxRejoinIntervalSec: 300,
  retryAttempts: 0,
  backoffSec: 10,
  teleportDetection: true,
  teleportGraceSec: 120,
  rejoinOnCrash: true,
  detectDisconnectUi: true,
  maxRamMb: 0,
};

export function isOnline(lastSeen: number | undefined, now = Date.now()) {
  return typeof lastSeen === "number" && now - lastSeen < 60_000 && now - lastSeen > -60_000;
}

export function parseRobloxServerLink(raw: string): { placeId: string; jobId: string } {
  const trimmed = raw.trim();
  if (!trimmed) return { placeId: "", jobId: "" };
  let text = trimmed;
  try {
    text = decodeURIComponent(trimmed);
  } catch {}

  const shareMatch = text.match(/\/share(?:_links)?\?[^#\s]*\bcode=([A-Za-z0-9]{6,58})/i);
  const placeMatch =
    text.match(/\/games\/(\d{1,20})/i) ??
    text.match(/[?&]placeId=(\d{1,20})/i) ??
    text.match(/placeId[=:](\d{1,20})/i);
  const codeMatch =
    text.match(/[?&](?:privateServerLinkCode|linkCode)=([A-Za-z0-9-]{6,64})/i) ??
    text.match(/[?&](?:gameInstanceId|jobId)=([A-Za-z0-9-]{1,64})/i);

  if (shareMatch) {
    return {
      placeId: placeMatch ? placeMatch[1].slice(0, 20) : "",
      jobId: `share-${shareMatch[1]}`.slice(0, 64),
    };
  }
  if (placeMatch || codeMatch) {
    return {
      placeId: placeMatch ? placeMatch[1].slice(0, 20) : "",
      jobId: codeMatch ? codeMatch[1].replace(/[^A-Za-z0-9-]/g, "").slice(0, 64) : "",
    };
  }
  if (/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(trimmed)) {
    return { placeId: "", jobId: trimmed.slice(0, 64) };
  }
  const digits = trimmed.replace(/\D/g, "").slice(0, 20);
  return { placeId: digits, jobId: "" };
}

export function formatRobloxTarget(placeId: string, jobId: string): string {
  const p = placeId.trim();
  const j = jobId.trim();
  if (j.startsWith("share-") && j.length > 6) {
    const base = `Link Share (${j.slice(6, 14)}…)`;
    return p ? `Place ${p} · ${base}` : base;
  }
  if (!p) return "";
  if (j && /^\d{10,64}$/.test(j)) {
    return `Place ${p} · VIP (${j.slice(0, 6)}…)`;
  }
  if (j) {
    return `Place ${p} · Job ${j.slice(0, 8)}`;
  }
  return `Place ${p}`;
}

export function ownedBy(device: { meta?: { ownerUid?: string } } | null, uid: string) {
  return Boolean(device?.meta?.ownerUid && device.meta.ownerUid === uid);
}

export function suggestGrid(count: number, width = 1280, height = 720) {
  const n = Math.max(1, count);
  const landscape = width >= height;
  let rows = 2;
  let cols = 2;
  if (n <= 1) {
    rows = 1;
    cols = 1;
  } else if (n === 2) {
    rows = landscape ? 1 : 2;
    cols = landscape ? 2 : 1;
  } else if (n === 3) {
    if (landscape) {
      rows = width >= 960 ? 1 : 2;
      cols = width >= 960 ? 3 : 2;
    } else {
      rows = 3;
      cols = 1;
    }
  } else if (n === 4) {
    rows = 2;
    cols = 2;
  } else if (n <= 6) {
    rows = landscape ? 2 : 3;
    cols = landscape ? 3 : 2;
  } else if (n <= 9) {
    rows = 3;
    cols = 3;
  } else {
    const big = Math.min(6, Math.ceil(Math.sqrt(n)));
    const small = Math.min(6, Math.ceil(n / big));
    rows = landscape ? small : big;
    cols = landscape ? big : small;
  }
  return { rows, cols, gap: 4, top: 24, bottom: 44 };
}
