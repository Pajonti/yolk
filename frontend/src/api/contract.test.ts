import { describe, expect, it } from 'vitest';
import type { components, paths } from './schema';
import type {
  ApiKeyView,
  AuditLogEntry,
  AuthStatusResponse,
  BackupInfo,
  DbCheckReport,
  DeleteImpact,
  GroupMappingView,
  LogEntry,
  OidcConfigView,
  OidcDiagnosticResult,
  RestrictionRule,
  SessionView,
  SettingItemView,
  SystemHealthReport,
  UserSummary,
} from './types';

type AssertAssignable<Sub, Super> = Sub extends Super ? true : never;
type RequiredPathKeys = keyof paths;

// Compile-time checks: every critical endpoint consumed by the frontend MUST exist in OpenAPI paths
const VERIFIED_PATHS: RequiredPathKeys[] = [
  '/health/live',
  '/health/ready',
  '/api/v1/auth/status',
  '/api/v1/setup',
  '/api/v1/auth/login',
  '/api/v1/auth/refresh',
  '/api/v1/auth/logout',
  '/api/v1/me',
  '/api/v1/me/password',
  '/api/v1/me/sessions',
  '/api/v1/me/sessions/{sessionId}',
  '/api/v1/users',
  '/api/v1/users/{id}/permissions',
  '/api/v1/users/{id}/restrictions',
  '/api/v1/users/{id}/delete-impact',
  '/api/v1/settings',
  '/api/v1/public-settings',
  '/api/v1/settings/oidc',
  '/api/v1/settings/oidc/test',
  '/api/v1/settings/oidc/group-mappings',
  '/api/v1/api-keys',
  '/api/v1/system/health',
  '/api/v1/system/db-check',
  '/api/v1/system/backups',
  '/api/v1/system/logs',
  '/api/v1/system/logs/level',
  '/api/v1/audit-logs',
];

// Compile-time structural key-compatibility checks against OpenAPI component schemas
type SchemaKeys<K extends keyof components['schemas']> = keyof components['schemas'][K];

const _schemaKeyChecks: [
  AssertAssignable<keyof AuthStatusResponse, SchemaKeys<'AuthStatusResponse'>>,
  AssertAssignable<keyof UserSummary, SchemaKeys<'UserSummary'>>,
  AssertAssignable<keyof SessionView, SchemaKeys<'SessionView'>>,
  AssertAssignable<keyof DeleteImpact, SchemaKeys<'DeleteImpact'>>,
  AssertAssignable<keyof RestrictionRule, SchemaKeys<'RestrictionRule'>>,
  AssertAssignable<keyof SettingItemView, SchemaKeys<'SettingItemView'>>,
  AssertAssignable<keyof OidcConfigView, SchemaKeys<'OidcConfigView'>>,
  AssertAssignable<keyof OidcDiagnosticResult, SchemaKeys<'OidcDiagnosticResult'>>,
  AssertAssignable<keyof GroupMappingView, SchemaKeys<'GroupMappingView'>>,
  AssertAssignable<keyof ApiKeyView, SchemaKeys<'ApiKeyView'>>,
  AssertAssignable<keyof BackupInfo, SchemaKeys<'BackupInfo'>>,
  AssertAssignable<keyof LogEntry, SchemaKeys<'LogEntry'>>,
  AssertAssignable<keyof SystemHealthReport, SchemaKeys<'SystemHealthReport'>>,
  AssertAssignable<keyof DbCheckReport, SchemaKeys<'DbCheckReport'>>,
  AssertAssignable<keyof AuditLogEntry, SchemaKeys<'AuditLogEntry'>>,
] = [true, true, true, true, true, true, true, true, true, true, true, true, true, true, true];

describe('OpenAPI ↔ TypeScript BFF contract', () => {
  it('verifies all Phase 0 BFF endpoints and DTO schemas are aligned', () => {
    expect(VERIFIED_PATHS.length).toBeGreaterThanOrEqual(27);
    expect(_schemaKeyChecks.every(Boolean)).toBe(true);
  });
});
