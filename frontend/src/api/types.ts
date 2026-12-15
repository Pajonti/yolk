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

// ============================================================================
// Phase 1: Libraries, Catalog, Drop, Metadata, Shelves, Readers & Notebook
// ============================================================================

export type ReadStatus =
  | 'UNSET'
  | 'UNREAD'
  | 'READING'
  | 'RE_READING'
  | 'READ'
  | 'PARTIALLY_READ'
  | 'PAUSED'
  | 'WONT_READ'
  | 'ABANDONED';

export const ALL_READ_STATUSES: ReadStatus[] = [
  'UNSET',
  'UNREAD',
  'READING',
  'RE_READING',
  'READ',
  'PARTIALLY_READ',
  'PAUSED',
  'WONT_READ',
  'ABANDONED',
];

export interface LibraryRootView {
  id: string;
  path: string;
  mediaSlot: string;
  isDefault: boolean;
}

export interface LibraryView {
  id: string;
  name: string;
  mediaType: string;
  organizationMode: string;
  storagePolicy: string;
  icon: string;
  coverAspectRatio: string;
  displayOrder: number;
  watchEnabled: boolean;
  autoScanCron: string | null;
  fileNamingPattern: string | null;
  allowedFormats: string[];
  formatPriority: string[];
  metadataPrecedence: string[];
  lastScanAt: string | null;
  workCount: number;
  roots: LibraryRootView[];
  assignedUserIds: string[];
}

export interface DirectoryEntry {
  name: string;
  path: string;
  directory: boolean;
  readable: boolean;
}

export interface WorkCardView {
  id: string;
  libraryId: string;
  mediaMode: string;
  isPhysical: boolean;
  title: string;
  sortTitle: string;
  subtitle: string | null;
  authors: string[];
  seriesId: string | null;
  seriesName: string | null;
  seriesPosition: string | null;
  publishedYear: number | null;
  language: string | null;
  pageCount: number | null;
  primaryFormat: string | null;
  primaryFileId: string | null;
  bookCoverHash: string | null;
  audioCoverHash: string | null;
  readStatus: ReadStatus;
  progressPercent: number;
  personalRating: number | null;
  isMissing: boolean;
  addedAt: string;
}

export interface CursorPage<T> {
  items: T[];
  nextCursor: string | null;
  hasMore: boolean;
  totalCount: number;
}

export interface MediaFileView {
  id: string;
  slot: string;
  role: string;
  folderBased: boolean;
  fileType: string;
  extension: string;
  fixedLayout: boolean;
  fileName: string;
  sizeBytes: number;
  durationSeconds: number | null;
  chapterCount: number;
  missing: boolean;
}

export interface EditionView {
  id: string;
  provider: string;
  title: string | null;
  isbn10: string | null;
  isbn13: string | null;
  asin: string | null;
  publisher: string | null;
  publishDate: string | null;
  pageCount: number | null;
  language: string | null;
  format: string | null;
  narrator: string | null;
  durationSeconds: number | null;
  primary: boolean;
}

export interface ContributorLinkView {
  id: string;
  name: string;
  kind: string;
  role: string;
}

export interface SeriesLinkView {
  id: string;
  title: string;
  positionStr: string | null;
  positionNum: number | null;
}

export interface IdentifierView {
  providerType: string;
  externalId: string;
  rating: number | null;
  reviewCount: number | null;
}

export interface ComicMetadataView {
  issueNumber: string | null;
  volumeName: string | null;
  volumeNumber: number | null;
  storyArc: string | null;
  storyArcNumber: string | null;
  imprint: string | null;
  comicFormat: string | null;
  blackAndWhite: boolean;
  manga: boolean;
  readingDirection: string | null;
  webLink: string | null;
  notes: string | null;
}

export interface WorkDetailView {
  card: WorkCardView;
  description: string | null;
  publisher: string | null;
  publishedDate: string | null;
  ageRating: number | null;
  contentRating: string | null;
  explicit: boolean;
  abridged: boolean;
  durationSeconds: number | null;
  metadataMatchScore: number;
  lockedFields: string[];
  editions: EditionView[];
  files: MediaFileView[];
  identifiers: IdentifierView[];
  contributors: ContributorLinkView[];
  series: SeriesLinkView[];
  categories: string[];
  tags: string[];
  moods: string[];
  comicCharacters: string[];
  comicTeams: string[];
  comicLocations: string[];
  comicMetadata: ComicMetadataView | null;
  shelfIds: string[];
  notebookCount: number;
}

export interface FacetBucket {
  value: string;
  count: number;
}

export interface CatalogFacets {
  languages: FacetBucket[];
  formats: FacetBucket[];
  mediaModes: FacetBucket[];
  readStatuses: FacetBucket[];
  categories: FacetBucket[];
  tags: FacetBucket[];
  missingCounts: Record<string, number>;
}

export interface SeriesSummaryView {
  id: string;
  title: string;
  bookCount: number;
  sampleWorkIds: string[];
}

export interface ContributorSummaryView {
  id: string;
  name: string;
  sortName: string;
  kind: string;
  bookCount: number;
}

export interface ShelfView {
  id: string;
  userId: string;
  name: string;
  description: string | null;
  icon: string;
  isPublic: boolean;
  koboSync: boolean;
  opdsExposed: boolean;
  bookCount: number;
  createdAt: string;
}

export interface MagicShelfView {
  id: string;
  userId: string | null;
  name: string;
  description: string | null;
  icon: string;
  isPublic: boolean;
  isSystem: boolean;
  templateKey: string | null;
  filterJson: string;
  koboSync: boolean;
  opdsExposed: boolean;
  bookCount: number;
}

export interface MagicShelfRuleLeaf {
  field: string;
  operator: string;
  value: string | number | boolean | string[];
}

export interface MagicShelfRuleGroup {
  op: 'AND' | 'OR';
  rules: Array<MagicShelfRuleLeaf | MagicShelfRuleGroup>;
}

export interface DashboardRail {
  id: string;
  titleKey: string;
  items: WorkCardView[];
}

export interface DashboardResponse {
  layout: string[];
  totalWorks: number;
  rails: DashboardRail[];
}

export interface DropFileView {
  id: string;
  fileName: string;
  extension: string;
  detectedFormat: string;
  sizeBytes: number;
  status: string;
  targetUserId: string | null;
  targetLibraryId: string | null;
  originalMeta: Record<string, unknown>;
  fetchedMeta: Record<string, unknown> | null;
  finalWorkId: string | null;
  errorMessage: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface MetadataCandidate {
  provider: string;
  externalId: string;
  confidence: number;
  title: string | null;
  subtitle: string | null;
  description: string | null;
  authors: string[];
  narrators: string[];
  publisher: string | null;
  publishedDate: string | null;
  publishedYear: number | null;
  language: string | null;
  pageCount: number | null;
  seriesName: string | null;
  seriesPosition: string | null;
  isbn10: string | null;
  isbn13: string | null;
  asin: string | null;
  categories: string[];
  tags: string[];
  moods: string[];
  coverUrl: string | null;
}

export interface CustomProviderView {
  id: string;
  name: string;
  mediaType: string;
  baseUrl: string;
  hasAuthHeader: boolean;
  enabled: boolean;
  priority: number;
  createdAt: string;
}

export interface FileProgressView {
  mediaFileId: string;
  positionData: string | null;
  positionHref: string | null;
  progressPercent: number;
  currentTimeSeconds: number | null;
  durationSeconds: number | null;
  trackIndex: number | null;
  source: string;
  deviceName: string | null;
  updatedAt: string;
}

export interface WorkProgressView {
  workId: string;
  readStatus: ReadStatus;
  isArchived: boolean;
  hideFromContinue: boolean;
  personalRating: number | null;
  progressPercent: number;
  dateStarted: string | null;
  dateFinished: string | null;
  timesStarted: number;
  lastReadAt: string | null;
  files: FileProgressView[];
}

export interface NotebookEntryView {
  id: string;
  workId: string;
  workTitle: string;
  workAuthors: string;
  mediaFileId: string | null;
  entryType: 'HIGHLIGHT' | 'NOTE' | 'BOOKMARK' | 'PDF_ANNOTATION';
  anchorType: 'CFI' | 'PAGE' | 'AUDIO_MS' | 'PDF_JSON';
  anchorValue: string;
  trackIndex: number | null;
  selectedText: string | null;
  noteContent: string | null;
  title: string | null;
  style: string;
  color: string;
  chapterTitle: string | null;
  priority: number;
  version: number;
  createdAt: string;
  updatedAt: string;
}

export interface CustomFontView {
  id: string;
  familyName: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  createdAt: string;
}

export interface ComicPageInfo {
  index: number;
  name: string;
  width: number;
  height: number;
  panoramic: boolean;
  mimeType: string;
}

export interface SeriesNeighbor {
  workId: string;
  fileId: string | null;
  positionStr: string | null;
}

export interface ComicManifestResponse {
  fileId: string;
  workId: string;
  title: string;
  pageCount: number;
  manga: boolean;
  readingDirection: string;
  pages: ComicPageInfo[];
  comicInfo: Record<string, unknown>;
  prevVolume: SeriesNeighbor | null;
  nextVolume: SeriesNeighbor | null;
}

export interface EpubInfoResponse {
  fileId: string;
  workId: string;
  fileName: string;
  fileType: string;
  opfPath: string | null;
  opfDir: string;
  fixedLayout: boolean;
  pageProgressionDirection: string;
  manifest: Array<{ id: string; href: string; mediaType: string; properties: string }>;
  spine: string[];
  entries: string[];
}
