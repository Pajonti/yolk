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
  countryCode?: string | null;
  countryName?: string | null;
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

// ==================== Phase 2: Acquisition, Clients, Monitoring, Requests & Notifications ====================

export interface QualityProfileView {
  id: string;
  name: string;
  mediaType: string;
  formats: string[];
  minSizeMb: number;
  maxSizeMb: number;
  upgradeAllowed: boolean;
  cutoffFormat: string | null;
  removeReplaced: boolean;
  isDefault: boolean;
}

export interface MetadataProfileView {
  id: string;
  name: string;
  allowedLanguages: string[];
  minPopularity: number;
  skipMissingDate: boolean;
  skipMissingIsbn: boolean;
  skipPartsAndSets: boolean;
  skipSeriesSecondary: boolean;
  isDefault: boolean;
}

export interface DelayProfileView {
  id: string;
  name: string;
  preferredProtocol: string;
  usenetDelayMinutes: number;
  torrentDelayMinutes: number;
  bypassIfHighestQuality: boolean;
  isDefault: boolean;
}

export interface IndexerView {
  id: string;
  prowlarrInstanceId: string | null;
  prowlarrIndexerId: number | null;
  name: string;
  protocol: string;
  baseUrl: string;
  hasApiKey: boolean;
  categories: number[];
  includeParentCategories: boolean;
  priority: number;
  enableRss: boolean;
  enableAutomatic: boolean;
  enableInteractive: boolean;
  freeleechOnly: boolean;
  dailyQueryLimit: number;
  queriesUsed24h: number;
  seedRatioLimit: number | null;
  seedTimeMinutes: number | null;
  downloadClientId: string | null;
  consecutiveFailures: number;
  cooldownUntil: string | null;
  lastError: string | null;
  enabled: boolean;
}

export interface ProwlarrView {
  id: string;
  name: string;
  baseUrl: string;
  syncEnabled: boolean;
  syncCategories: number[];
  lastSyncedAt: string | null;
  lastError: string | null;
}

export interface PathRemapRule {
  remotePrefix: string;
  localPrefix: string;
}

export interface DownloadClientView {
  id: string;
  name: string;
  clientType: string;
  protocol: string;
  host: string;
  port: number;
  useSsl: boolean;
  urlBase: string;
  username: string | null;
  hasPassword: boolean;
  hasApiKey: boolean;
  ebookCategory: string;
  audiobookCategory: string;
  comicCategory: string;
  enableEbook: boolean;
  enableAudiobook: boolean;
  enableComic: boolean;
  removeOnImport: boolean;
  priority: number;
  pathRemaps: PathRemapRule[];
  enabled: boolean;
  lastHealthStatus: string;
  lastHealthCheckedAt: string | null;
  lastError: string | null;
}

export interface PathDoctorStep {
  step: number;
  code: string;
  title: string;
  status: 'PASS' | 'WARN' | 'FAIL' | 'SKIP';
  detail: string;
}

export interface PathDoctorReport {
  clientId: string;
  clientName: string;
  clientType: string;
  overallHealthy: boolean;
  hardlinkSupported: boolean;
  remoteDownloadDir: string | null;
  resolvedLocalDownloadDir: string;
  checkedLibraryRoot: string;
  steps: PathDoctorStep[];
  suggestedRemap: { remotePrefix: string; localPrefix: string; reason: string } | null;
}

export interface RawRelease {
  indexerId: string;
  indexerName: string;
  indexerPriority: number;
  protocol: string;
  guid: string;
  title: string;
  downloadUrl: string;
  infoUrl: string | null;
  infoHash: string | null;
  sizeBytes: number;
  seeders: number;
  peers: number;
  freeleech: boolean;
  publishedAt: string | null;
  categories: number[];
  detectedFormat: string;
  detectedLanguage: string | null;
  retail: boolean;
  unabridged: boolean;
  abridged: boolean;
  extractedNarrator: string | null;
  extractedYear: number | null;
  slskdResult: boolean;
  slskdUsername: string | null;
  slskdFilename: string | null;
}

export interface ScoreBreakdown {
  total: number;
  formatScore: number;
  languageScore: number;
  editionScore: number;
  narratorScore: number;
  yearScore: number;
  popularityScore: number;
  audioDensityScore: number;
  identifierMatchScore: number;
  indexerPriorityScore: number;
  notes: Record<string, number>;
}

export interface EvaluatedRelease {
  release: RawRelease;
  accepted: boolean;
  isUpgrade: boolean;
  meetsCutoff: boolean;
  score: ScoreBreakdown;
  rejections: Array<{ spec: string; message: string }>;
}

export interface SearchDebugTrace {
  workId: string;
  workTitle: string;
  mediaSlot: string;
  searchedAt: string;
  queriesExecuted: Array<{ level: number; strategy: string; query: string }>;
  indexerTraces: Array<{
    indexerId: string;
    indexerName: string;
    status: string;
    rawItems: number;
    cannedFeedFiltered: boolean;
    latencyMs: number;
    error: string | null;
  }>;
  totalRawCount: number;
  acceptedCount: number;
  rejectedCount: number;
}

export interface InteractiveSearchResult {
  workId: string;
  mediaSlot: string;
  accepted: EvaluatedRelease[];
  rejected: EvaluatedRelease[];
  debug: SearchDebugTrace;
}

export interface SlskdSearchResult {
  username: string;
  filename: string;
  sizeBytes: number;
  bitRate: number;
  freeUploadSlots: number;
  queueLength: number;
  extension: string;
}

export interface DownloadView {
  id: string;
  workId: string;
  workTitle: string | null;
  mediaSlot: string;
  indexerId: string | null;
  downloadClientId: string | null;
  protocol: string;
  releaseTitle: string;
  releaseGuid: string;
  infoHash: string | null;
  externalId: string | null;
  sizeBytes: number;
  qualityFormat: string | null;
  state: string;
  progressPercent: number;
  downloadPath: string | null;
  importedFileId: string | null;
  isUpgrade: boolean;
  isSlskd: boolean;
  heldUntil: string | null;
  stalledSince: string | null;
  errorMessage: string | null;
  grabbedAt: string;
  completedAt: string | null;
  importedAt: string | null;
  updatedAt: string;
}

export interface PendingReleaseView {
  id: string;
  workId: string;
  workTitle: string | null;
  mediaSlot: string;
  reason: string;
  releaseTitle: string;
  protocol: string;
  score: number;
  releaseAfter: string;
  createdAt: string;
}

export interface BlocklistView {
  id: string;
  scope: string;
  workId: string | null;
  workTitle: string | null;
  releaseGuid: string | null;
  infoHash: string | null;
  releaseTitle: string;
  reason: string;
  createdAt: string;
}

export interface HistoryView {
  id: number;
  workId: string | null;
  workTitle: string | null;
  downloadId: string | null;
  eventType: string;
  mediaSlot: string | null;
  releaseTitle: string | null;
  detailsJson: string;
  createdAt: string;
}

export interface CalendarItem {
  workId: string;
  title: string;
  authorName: string | null;
  publishedDate: string;
  publishedYear: number | null;
  mediaMode: string;
  acquisitionStatus: string;
  monitored: boolean;
  holdUntil: string | null;
  hasFile: boolean;
}

export interface RecommendationView {
  id: string;
  provider: string;
  foreignId: string;
  title: string;
  authorName: string | null;
  coverUrl: string | null;
  publishedYear: number | null;
  language: string | null;
  reason: string | null;
  score: number;
}

export interface ImportListView {
  id: string;
  name: string;
  provider: string;
  sourceRef: string;
  targetLibraryId: string | null;
  mediaMode: string;
  syncIntervalHours: number;
  autoMonitor: boolean;
  enabled: boolean;
  lastSyncedAt: string | null;
  lastError: string | null;
}

export interface RequestSearchItem {
  provider: string;
  foreignId: string;
  title: string;
  authorName: string | null;
  coverUrl: string | null;
  publishedYear: number | null;
  language: string | null;
  existingWorkId: string | null;
  existingMediaMode: string | null;
  alreadyInCatalog: boolean;
}

export interface RequestView {
  id: string;
  userId: string;
  username: string | null;
  requestedForUsername: string | null;
  kind: 'BOOK' | 'AUTHOR';
  foreignId: string | null;
  provider: string | null;
  title: string;
  authorName: string | null;
  coverUrl: string | null;
  mediaMode: 'EBOOK' | 'AUDIOBOOK' | 'BOTH';
  language: string;
  status: 'PENDING' | 'APPROVED' | 'DECLINED' | 'FULFILLED' | 'FAILED';
  autoApproved: boolean;
  reviewerId: string | null;
  reviewerNote: string | null;
  workId: string | null;
  createdAt: string;
  resolvedAt: string | null;
  updatedAt: string;
}

export interface NotificationChannelView {
  id: string;
  name: string;
  channelType: 'WEBHOOK' | 'NTFY' | 'APPRISE' | 'SMTP';
  targetPreview: string;
  hasSecret: boolean;
  headers: Record<string, string>;
  template: Record<string, string>;
  events: string[];
  enabled: boolean;
  consecutiveFailures: number;
  lastError: string | null;
  lastSentAt: string | null;
  createdAt: string;
}

export interface NotificationDeliveryView {
  id: string;
  channelId: string;
  channelName: string;
  eventType: string;
  status: string;
  attemptCount: number;
  maxAttempts: number;
  nextAttemptAt: string;
  httpStatus: number | null;
  lastError: string | null;
  createdAt: string;
  sentAt: string | null;
}

// ---- Phase 3: Audio Streaming, FFmpeg Tools, Podcasts & Playlists ----

export interface AudioTrackView {
  index: number;
  fileName: string;
  startOffset: number;
  duration: number;
  mimeType: string;
  streamUrl: string;
}

export interface AudioChapterView {
  id: number;
  start: number;
  end: number;
  title: string;
  locked: boolean;
}

export interface AudioBookmarkView {
  id: string;
  workId: string;
  timeSeconds: number;
  title: string;
  noteContent: string | null;
  color: string;
  chapterTitle: string | null;
  createdAt: string;
}

export interface PlaybackSessionView {
  sessionId: string;
  itemType: 'WORK' | 'PODCAST_EPISODE';
  workId: string | null;
  podcastId: string | null;
  podcastEpisodeId: string | null;
  mediaFileId: string | null;
  title: string;
  author: string | null;
  coverUrl: string | null;
  playMethod: 'DIRECT' | 'HLS';
  negotiationReason: string;
  hlsPlaylistUrl: string | null;
  currentTimeSeconds: number;
  durationSeconds: number;
  tracks: AudioTrackView[];
  chapters: AudioChapterView[];
  bookmarks: AudioBookmarkView[];
}

export interface ChapterEditorItem {
  id: number;
  start: number;
  end: number;
  title: string;
  locked: boolean;
  startFormatted: string;
  endFormatted: string;
}

export interface ChapterEditorView {
  workId: string;
  mediaFileId: string;
  workTitle: string;
  durationSeconds: number;
  asin: string | null;
  tracks: AudioTrackView[];
  chapters: ChapterEditorItem[];
}

export interface AudnexusLookupResponse {
  asin: string;
  region: string;
  applied: boolean;
  applyMode: string;
  matchedCount: number;
  chapters: ChapterEditorItem[];
}

export interface EmbedPreviewResponse {
  workId: string;
  mediaFileId: string;
  storagePolicy: string;
  hasCover: boolean;
  coverSlot: string | null;
  chapterCount: number;
  trackCount: number;
  hardlinkedTrackCount: number;
  tags: Record<string, string>;
}

export interface EmbedResult {
  jobId: string;
  workId: string;
  filesProcessed: number;
  hardlinksBrokenSafely: number;
  coverEmbedded: boolean;
  chaptersEmbedded: number;
  updatedChecksums: string[];
}

export interface MergeM4bResult {
  jobId: string;
  status: string;
  workId: string;
  mediaFileId: string;
  outputFileName: string | null;
  codecUsed: string | null;
  streamCopied: boolean;
  durationSeconds: number;
  sizeBytes: number;
  chaptersEmbedded: number;
  backupDir: string | null;
}

export interface PodcastSummaryView {
  id: string;
  libraryId: string;
  title: string;
  author: string | null;
  description: string | null;
  feedUrl: string;
  coverUrl: string | null;
  itunesId: string | null;
  language: string | null;
  podcastType: string;
  explicit: boolean;
  autoDownload: boolean;
  autoDownloadCron: string;
  maxEpisodesToKeep: number;
  maxNewEpisodes: number;
  lastEpisodeCheckAt: string | null;
  failedCheckCount: number;
  lastError: string | null;
  genres: string[];
  tags: string[];
  downloadedEpisodeCount: number;
  addedAt: string;
}

export interface EpisodeProgressView {
  currentTimeSeconds: number;
  durationSeconds: number;
  progressPercent: number;
  isFinished: boolean;
  updatedAt: string;
}

export interface PodcastEpisodeView {
  id: string;
  podcastId: string;
  guid: string;
  season: string | null;
  episodeNumber: string | null;
  episodeType: string;
  title: string;
  subtitle: string | null;
  description: string | null;
  pubDate: string | null;
  publishedAt: string;
  enclosureUrl: string | null;
  enclosureSizeBytes: number;
  enclosureType: string | null;
  fileSizeBytes: number;
  durationSeconds: number;
  isDownloaded: boolean;
  streamUrl: string | null;
  chapters: AudioChapterView[];
  progress: EpisodeProgressView | null;
}

export interface PodcastDetailView {
  podcast: PodcastSummaryView;
  episodes: PodcastEpisodeView[];
}

export interface RemoteEpisodeView {
  guid: string;
  title: string;
  subtitle: string | null;
  description: string | null;
  season: string | null;
  episodeNumber: string | null;
  episodeType: string;
  pubDate: string | null;
  publishedAt: string;
  enclosureUrl: string | null;
  enclosureSizeBytes: number;
  enclosureType: string | null;
  durationSeconds: number;
  chapterCount: number;
  alreadyDownloaded: boolean;
  existingEpisodeId: string | null;
}

export interface FeedCheckResult {
  podcastId: string;
  checkedAt: string;
  totalRemoteEpisodes: number;
  alreadyDownloadedCount: number;
  remoteEpisodes: RemoteEpisodeView[];
}

export interface ItunesPodcastResult {
  itunesId: string;
  title: string;
  author: string;
  feedUrl: string;
  imageUrl: string;
  itunesPageUrl: string;
  primaryGenre: string;
  genres: string[];
  trackCount: number;
  explicit: boolean;
  alreadyInLibrary: boolean;
}

export interface OpmlFeedPreview {
  title: string;
  feedUrl: string;
  htmlUrl: string;
  alreadySubscribed: boolean;
}

export interface ResolvedPlaylistItemView {
  id: string;
  itemType: 'WORK' | 'PODCAST_EPISODE';
  itemId: string;
  podcastId: string | null;
  sortOrder: number;
  title: string;
  subtitle: string | null;
  coverUrl: string | null;
  durationSeconds: number;
  currentTimeSeconds: number;
  progressPercent: number;
  isFinished: boolean;
  playable: boolean;
  addedAt: string;
}

export interface PlaylistView {
  id: string;
  userId: string;
  libraryId: string | null;
  name: string;
  description: string | null;
  itemCount: number;
  totalDurationSeconds: number;
  items: ResolvedPlaylistItemView[];
  createdAt: string;
  updatedAt: string;
}

// ============================================================================
// Phase 4: E-Readers, Protocols, Send-to-eReader, RSS, Shares, Hardcover & QR
// ============================================================================

export interface KoboSettingsView {
  token: string;
  apiEndpointPath: string;
  proxyEnabled: boolean;
  autoSyncAllShelves: boolean;
  convertToKepub: boolean;
  convertCbxToKepub: boolean;
  cbxJpegQuality: number;
  progressMinThreshold: number;
  progressFinishedThreshold: number;
  forceFullSync: boolean;
  lastSyncAt: string | null;
  syncedBookCount: number;
}

export interface ProtocolCredentialView {
  id: string;
  protocol: string;
  username: string;
  opdsSortOrder: string;
  opdsMenu: string[];
  active: boolean;
  lastUsedAt: string | null;
  createdAt: string;
}

export interface EmailProviderView {
  id: string;
  userId: string;
  name: string;
  providerType: string;
  host: string;
  port: number;
  username: string | null;
  hasSecret: boolean;
  fromAddress: string;
  useStarttls: boolean;
  useSsl: boolean;
  shared: boolean;
  isDefault: boolean;
  createdAt: string;
}

export interface EreaderDeviceView {
  id: string;
  userId: string;
  providerId: string | null;
  name: string;
  email: string;
  deviceType: string;
  preferredFormat: string;
  customSubject: string | null;
  shared: boolean;
  isDefault: boolean;
  autoSendEnabled: boolean;
  autoSendDelayMinutes: number;
  createdAt: string;
}

export interface SendEmailResult {
  recipient: string;
  subject: string;
  fileName: string;
  sentFormat: string;
  convertedWithCalibre: boolean;
  attachmentBytes: number;
  sentAt: string;
}

export interface ScheduledAutoSendView {
  id: string;
  userId: string;
  deviceId: string;
  workId: string;
  mediaFileId: string | null;
  status: string;
  sendAfter: string;
  attempts: number;
  lastError: string | null;
  sentAt: string | null;
  createdAt: string;
}

export interface RssFeedView {
  id: string;
  slug: string;
  feedPath: string;
  userId: string;
  entityType: string;
  entityId: string;
  title: string;
  description: string | null;
  ownerName: string | null;
  ownerEmail: string | null;
  preventIndexing: boolean;
  createdAt: string;
  updatedAt: string;
}

export interface PublicShareView {
  id: string;
  slug: string;
  sharePath: string;
  itemType: string;
  itemId: string;
  itemTitle: string;
  passwordProtected: boolean;
  downloadable: boolean;
  accentColor: string | null;
  expiresAt: string | null;
  viewCount: number;
  createdBy: string;
  createdAt: string;
}

export interface HardcoverSettingsView {
  hasApiToken: boolean;
  syncProgress: boolean;
  syncAnnotations: boolean;
  autoFetchIds: boolean;
  lastSyncedAt: string | null;
  lastError: string | null;
}

export interface HardcoverBlacklistView {
  workId: string;
  blacklistProgress: boolean;
  blacklistAnnotations: boolean;
  hardcoverId: string | null;
}

export interface HardcoverSyncWorkResult {
  workId: string;
  hardcoverBookId: string | null;
  progressPushed: boolean;
  annotationsPushed: number;
  skippedReason: string | null;
}

export interface HardcoverMatchCandidateView {
  id: string;
  workId: string;
  workTitle: string;
  candidateHardcoverId: string;
  candidateSlug: string | null;
  candidateTitle: string;
  candidateAuthor: string | null;
  confidence: number;
  status: string;
  createdAt: string;
  reviewedAt: string | null;
}

export interface RemoteInitResponse {
  id: string;
  code: string;
  pollSecret: string;
  approveUrl: string;
  qrSvg: string;
  expiresAt: string;
}

export interface RemoteApproveResponse {
  code: string;
  status: string;
  deviceLabel: string | null;
  approvedAt: string;
}

// ==================== Phase 5: Pipelines, Duplicates, Migrations, Metadata Manager, Custom Fields, Analytics & Ops ====================

export interface PipelineCapabilitiesView {
  enabled: boolean;
  ebookConvertAvailable: boolean;
  ebookPolishAvailable: boolean;
  ebookMetaAvailable: boolean;
  kepubifyAvailable: boolean;
  bsdtarAvailable: boolean;
  sevenZipAvailable: boolean;
  maxConcurrent: number;
  supportedFormats: string[];
  targetFormats: string[];
}

export interface ConversionJobView {
  id: string;
  batchId: string | null;
  jobType: string;
  workId: string;
  workTitle: string | null;
  mediaFileId: string | null;
  sourceFormat: string;
  targetFormat: string;
  status: string;
  progressPercent: number;
  outputMediaFileId: string | null;
  outputPath: string | null;
  backupPath: string | null;
  logOutput: string | null;
  errorMessage: string | null;
  startedAt: string | null;
  finishedAt: string | null;
  createdAt: string;
}

export interface FixResultView {
  jobId: string;
  workId: string;
  mediaFileId: string;
  modified: boolean;
  brokeHardlink: boolean;
  backupPath: string | null;
  partialMd5Before: string;
  partialMd5After: string;
  utf8FixedCount: number;
  bodyIdFixedCount: number;
  duplicateEntriesRemoved: number;
  languageNormalizedCount: number;
  brokenImagesRemoved: number;
  fontsStrippedCount: number;
  scriptsRemovedCount: number;
  amazonIdsRemovedCount: number;
  notes: string[];
}

export interface PlannedMoveView {
  workId: string;
  workTitle: string;
  mediaFileId: string;
  currentRelPath: string;
  targetRelPath: string;
  changed: boolean;
  conflict: boolean;
  note: string;
}

export interface OrganizePlanView {
  scope: string;
  targetId: string;
  template: string;
  totalFiles: number;
  plannedChanges: number;
  conflicts: number;
  items: PlannedMoveView[];
}

export interface DuplicateWorkItem {
  workId: string;
  libraryId: string;
  title: string;
  authors: string[];
  formats: string[];
  fileCount: number;
  totalSizeBytes: number;
  metadataScore: number;
  primaryFileId: string | null;
  bookCoverHash: string | null;
  addedAt: string;
}

export interface DuplicateGroupView {
  groupId: string;
  signals: string[];
  maxConfidence: number;
  matchedKeys: string[];
  dismissed: boolean;
  members: DuplicateWorkItem[];
}

export interface DuplicateResolutionPreview {
  strategy: string;
  survivorWorkId: string;
  survivorTitle: string;
  removedWorkIds: string[];
  filesReparented: number;
  filesDeleted: number;
  bytesToFree: number;
  freeDiskBytes: number;
  diskSpaceSufficient: boolean;
  backupEnabled: boolean;
  warnings: string[];
}

export interface MigrationRunView {
  id: string;
  sourceType: string;
  status: string;
  targetLibraryId: string | null;
  sourceLabel: string | null;
  preview: Record<string, unknown>;
  stats: Record<string, unknown>;
  errorMessage: string | null;
  startedAt: string | null;
  finishedAt: string | null;
  rolledBackAt: string | null;
  createdAt: string;
}

export interface RollbackPreviewView {
  runId: string;
  sourceType: string;
  status: string;
  totalEntries: number;
  toDeleteCount: number;
  toRestoreCount: number;
  deletesByEntityType: Record<string, number>;
  restoresByEntityType: Record<string, number>;
}

export interface UnmatchedUnitView {
  id: string;
  libraryId: string;
  path: string;
  mediaType: string;
  guessedAuthor: string | null;
  guessedTitle: string | null;
  seriesHint: string | null;
  ignored: boolean;
  createdAt: string;
}

export interface MetadataEntityItemView {
  id: string;
  axis: string;
  name: string;
  normalizedName: string;
  workCount: number;
}

export interface SimilarClusterView {
  axis: string;
  similarity: number;
  suggestedTarget: MetadataEntityItemView;
  members: MetadataEntityItemView[];
}

export interface CustomFieldDefView {
  id: string;
  slug: string;
  label: string;
  fieldType: 'TEXT' | 'INT' | 'FLOAT' | 'BOOL' | 'RATING' | 'ENUM' | 'DATE' | 'MULTI_TEXT';
  description: string | null;
  enumOptions: string[];
  defaultValue: string | null;
  showOnCard: boolean;
  displayOrder: number;
  createdAt: string;
}

export interface WorkCustomValueView {
  fieldId: string;
  slug: string;
  label: string;
  fieldType: string;
  enumOptions: string[];
  valueText: string | null;
  valueNum: number | null;
  valueBool: boolean | null;
  valueList: string[];
}

export interface ReadingDnaView {
  pace: number;
  consistency: number;
  genreDiversity: number;
  completionRate: number;
  audioMix: number;
  nightOwl: number;
  seriesOrderScore: number;
  deepReader: number;
  archetype: string;
}

export interface ReadingGoalView {
  year: number;
  targetBooks: number;
  targetHours: number;
  targetPages: number;
  actualBooks: number;
  actualHours: number;
  actualPages: number;
  expectedBooksByToday: number;
  booksPaceDelta: number;
  paceStatus: string;
}

export interface PersonalAnalyticsView {
  year: number;
  booksFinishedYear: number;
  booksFinishedTotal: number;
  booksReading: number;
  totalHoursYear: number;
  totalPagesYear: number;
  avgRating: number;
  currentStreakDays: number;
  longestStreakDays: number;
  tbrCount: number;
  tbrEstimatedMonths: number;
  avgDropOffPercent: number;
  abandonedCount: number;
  heatmap52Weeks: Array<{ dateYmd: string; minutes: number; sessions: number; intensity: number }>;
  circadian24h: Array<{ hour: number; minutes: number; sessions: number }>;
  preferredDays: Array<{ dayOfWeek: number; label: string; minutes: number; sessions: number }>;
  monthlyVelocity: Array<{ month: number; booksFinished: number; hours: number; pages: number }>;
  ratingDistribution: Array<{ stars: number; count: number }>;
  dropOffBuckets: Array<{ range: string; count: number }>;
  seriesProgress: Array<{ seriesId: string; title: string; totalOwned: number; readCount: number; percentComplete: number }>;
  finishFunnel: { ownedTotal: number; startedCount: number; pastHalfwayCount: number; finishedCount: number; completionRatePercent: number };
  readingDna: ReadingDnaView;
  goal: ReadingGoalView;
}

export interface YearInReviewView {
  year: number;
  username: string;
  booksFinished: number;
  hoursConsumed: number;
  pagesRead: number;
  longestStreakDays: number;
  avgRating: number;
  favoriteHour: number;
  dnaArchetype: string;
  topAuthors: Array<{ label: string; count: number }>;
  topGenres: Array<{ label: string; count: number }>;
  highestRatedTitle: string | null;
  coverWorkIds: string[];
}

export interface AdminAnalyticsView {
  totalWorks: number;
  totalFiles: number;
  totalStorageBytes: number;
  totalUsers: number;
  catalogGrowth24m: Array<{ yearMonth: string; addedCount: number; cumulativeTotal: number }>;
  storageByFormat: Array<{ format: string; fileCount: number; totalBytes: number }>;
  storageByLibrary: Array<{ libraryId: string; libraryName: string; workCount: number; totalBytes: number }>;
  languages: Array<{ label: string; count: number }>;
  metadataHealth: {
    overallScorePercent: number;
    totalWorks: number;
    missingCover: number;
    missingDescription: number;
    missingIsbn: number;
    missingAuthor: number;
    missingYear: number;
  };
  conversionSankey: Array<{ sourceFormat: string; targetFormat: string; totalCount: number; completedCount: number; failedCount: number }>;
  searchSuccess: {
    totalSearches: number;
    successfulSearches: number;
    zeroResultSearches: number;
    successRatePercent: number;
    topQueries: Array<{ label: string; count: number }>;
    topZeroResultQueries: Array<{ label: string; count: number }>;
  };
  accessChannels: Array<{ channel: string; activeCount: number }>;
  security: {
    loginSuccess30d: number;
    loginFailed30d: number;
    topFailedIps: Array<{ label: string; count: number }>;
    topCountries: Array<{ label: string; count: number }>;
  };
}

export interface CacheBucketInfo {
  key: string;
  label: string;
  itemCount: number;
  sizeBytes: number;
  location: string;
}

export interface PurgeCachesResult {
  purgedCategories: string[];
  itemsRemoved: number;
  bytesFreed: number;
}
