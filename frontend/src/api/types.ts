export type RolePreset = 'ROOT' | 'ADMIN' | 'USER' | 'REQUESTER' | 'GUEST';

export const ALL_PERMISSIONS = [
  'IS_ADMIN',
  'CAN_READ',
  'CAN_LISTEN',
  'CAN_DOWNLOAD',
  'CAN_SEND_EMAIL',
  'CAN_SHARE_PUBLIC',
  'CAN_CREATE_RSS',
  'CAN_UPLOAD',
  'CAN_EDIT_METADATA',
  'CAN_BULK_EDIT',
  'CAN_DELETE_BOOK',
  'CAN_MANAGE_LIBRARY',
  'CAN_ACCESS_DROP',
  'CAN_ORGANIZE_FILES',
  'CAN_RUN_TOOLS',
  'CAN_MANAGE_PUBLIC_SHELVES',
  'CAN_REQUEST',
  'CAN_AUTO_APPROVE_REQUEST',
  'CAN_MANAGE_REQUESTS',
  'CAN_MANAGE_ACQUISITION',
  'CAN_SYNC_KOBO',
  'CAN_SYNC_KOREADER',
  'CAN_ACCESS_OPDS',
  'CAN_ACCESS_KOMGA',
  'CAN_VIEW_OWN_STATS',
  'CAN_VIEW_LIBRARY_STATS',
  'CAN_MANAGE_FONTS_ICONS',
  'CAN_ACCESS_TASKS',
  'CAN_MANAGE_METADATA_CONFIG',
  'CAN_MANAGE_GLOBAL_SETTINGS',
] as const;

export type Permission = (typeof ALL_PERMISSIONS)[number];

export interface AuthStatusResponse {
  initialized: boolean;
  authMode: string;
  oidcEnabled: boolean;
  ssoOnly: boolean;
  oidcButtonLabel: string;
  version: string;
}

export interface UserSummary {
  id: string;
  username: string;
  displayName: string;
  email: string | null;
  rolePreset: RolePreset;
  active: boolean;
  locked: boolean;
  mustChangePassword: boolean;
  provisioningMethod: string;
  locale: string;
  theme: string;
  themeAccent: string;
  oledDark: boolean;
  uiFont: string;
  permissions: Permission[];
  lastSeenAt: string | null;
  createdAt: string;
}

export interface SessionView {
  id: string;
  deviceLabel: string;
  userAgent: string | null;
  ipAddress: string | null;
  rememberMe: boolean;
  current: boolean;
  lastUsedAt: string | null;
  expiresAt: string;
  createdAt: string;
}

export interface DeleteImpact {
  activeSessions: number;
  apiKeys: number;
  restrictions: number;
}

export type RestrictionType =
  | 'LIBRARY'
  | 'CATEGORY'
  | 'TAG'
  | 'MOOD'
  | 'EXPLICIT'
  | 'AGE_RATING'
  | 'CUSTOM_FIELD';

export type RestrictionMode = 'ALLOW_ONLY' | 'EXCLUDE';

export interface RestrictionRule {
  id?: string | null;
  type: RestrictionType;
  mode: RestrictionMode;
  targetValue: string;
}

export interface SettingItemView {
  key: string;
  category: string;
  type: 'STRING' | 'BOOLEAN' | 'INTEGER' | 'ENUM' | 'SECRET';
  value: string;
  defaultValue: string;
  description: string;
  secret: boolean;
  hasValue: boolean;
  publicVisible: boolean;
  allowedValues: string[];
  minValue: number | null;
  maxValue: number | null;
}

export interface OidcConfigView {
  enabled: boolean;
  forceDisableEnvActive: boolean;
  ssoOnly: boolean;
  buttonLabel: string;
  issuerUrl: string;
  clientId: string;
  hasClientSecret: boolean;
  scopes: string;
  autoProvision: boolean;
  adminGroup: string;
  groupClaim: string;
}

export interface OidcDiagnosticResult {
  ok: boolean;
  issuer: string | null;
  authorizationEndpoint: string | null;
  tokenEndpoint: string | null;
  jwksUri: string | null;
  jwkKeyCount: number;
  error: string | null;
}

export interface GroupMappingView {
  id: string;
  groupName: string;
  rolePreset: RolePreset;
  permissionsJson: string | null;
  libraryIdsJson: string | null;
}

export interface ApiKeyView {
  id: string;
  userId: string;
  name: string;
  description: string | null;
  keyPrefix: string;
  active: boolean;
  expiresAt: string | null;
  lastUsedAt: string | null;
  createdAt: string;
}

export interface CreatedApiKey {
  key: ApiKeyView;
  rawSecret: string;
}

export interface BackupInfo {
  fileName: string;
  sizeBytes: number;
  createdAt: string;
}

export interface BackupListResponse {
  restorePending: boolean;
  items: BackupInfo[];
}

export interface RestoreStageResult {
  staged: boolean;
  pendingFile: string;
  message: string;
}

export interface LogEntry {
  timestamp: string;
  level: string;
  logger: string;
  threadName: string;
  message: string;
  exception: string | null;
}

export interface LogsResponse {
  currentLevel: string;
  items: LogEntry[];
}

export interface DiskProbe {
  name: string;
  path: string;
  exists: boolean;
  readable: boolean;
  writable: boolean;
  freeBytes: number;
  totalBytes: number;
  status: string;
}

export interface BinaryProbe {
  name: string;
  available: boolean;
  version: string | null;
}

export interface SystemHealthReport {
  status: string;
  version: string;
  timestamp: string;
  uptimeSeconds: number;
  javaVersion: string;
  storageMode: string;
  heapUsedBytes: number;
  heapMaxBytes: number;
  activeWebSockets: number;
  restorePending: boolean;
  database: Record<string, unknown>;
  disks: DiskProbe[];
  binaries: BinaryProbe[];
}

export interface DbCheckReport {
  integrityOk: boolean;
  integrityMessages: string[];
  foreignKeysOk: boolean;
  foreignKeyViolations: Array<{
    table: string;
    rowId: number;
    parent: string;
    fkId: number;
  }>;
}

export interface AuditLogEntry {
  id: number;
  timestamp: string;
  action: string;
  severity: string;
  actorUserId: string | null;
  actorUsername: string | null;
  targetType: string | null;
  targetId: string | null;
  ipAddress: string | null;
  userAgent: string | null;
  detailsJson: string | null;
}

export interface AuditQueryResult {
  items: AuditLogEntry[];
  total: number;
}
