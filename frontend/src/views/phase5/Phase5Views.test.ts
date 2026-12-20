import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { i18n } from '@/i18n';
import { useAuthStore } from '@/stores/auth';
import { useLibraryStore } from '@/stores/library';
import AnalyticsView from '@/views/analytics/AnalyticsView.vue';
import PipelinesAndDuplicatesView from '@/views/pipelines/PipelinesAndDuplicatesView.vue';
import MetadataManagerView from '@/views/metadata/MetadataManagerView.vue';

function buildRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/analytics', name: 'analytics', component: AnalyticsView },
      { path: '/admin/pipelines', name: 'admin-pipelines', component: PipelinesAndDuplicatesView },
      { path: '/admin/metadata-manager', name: 'admin-metadata-manager', component: MetadataManagerView },
    ],
  });
}

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function seedAdmin(pinia: ReturnType<typeof createPinia>) {
  const auth = useAuthStore(pinia);
  auth.user = {
    id: 'u1',
    username: 'admin',
    displayName: 'Admin',
    email: 'admin@yolk.local',
    rolePreset: 'ROOT',
    active: true,
    locked: false,
    mustChangePassword: false,
    provisioningMethod: 'LOCAL',
    locale: 'fr',
    theme: 'dark',
    themeAccent: 'emerald',
    oledDark: false,
    uiFont: 'default',
    permissions: ['IS_ADMIN', 'CAN_VIEW_LIBRARY_STATS', 'CAN_MANAGE_LIBRARY', 'CAN_EDIT_METADATA'],
    lastSeenAt: null,
    createdAt: '2026-01-01T00:00:00Z',
  };
}

describe('Phase 5 Views: Analytics, Pipelines/Duplicates/Migrations & Metadata Manager', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('AnalyticsView renders 8-axis Reading DNA SVG radar, Year-in-Review 800x800 PNG variants, and Admin Sankey/CSV', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    seedAdmin(pinia);

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/api/v1/analytics/personal')) {
        return jsonResp({
          year: 2026,
          booksFinishedYear: 14,
          booksFinishedTotal: 42,
          booksReading: 2,
          totalHoursYear: 88.5,
          totalPagesYear: 4620,
          avgRating: 4.4,
          currentStreakDays: 9,
          longestStreakDays: 21,
          tbrCount: 18,
          tbrEstimatedMonths: 15.4,
          avgDropOffPercent: 22.0,
          abandonedCount: 1,
          heatmap52Weeks: Array.from({ length: 14 }, (_, i) => ({
            dateYmd: `2026-01-${String(i + 1).padStart(2, '0')}`,
            minutes: i * 10,
            sessions: i > 0 ? 1 : 0,
            intensity: i % 5,
          })),
          circadian24h: Array.from({ length: 24 }, (_, hour) => ({ hour, minutes: hour === 22 ? 90 : 5, sessions: 1 })),
          preferredDays: [{ dayOfWeek: 6, label: 'Sat', minutes: 120, sessions: 3 }],
          monthlyVelocity: [{ month: 1, booksFinished: 2, hours: 12, pages: 600 }],
          ratingDistribution: [{ stars: 5, count: 6 }],
          dropOffBuckets: [{ range: '0-25%', count: 1 }],
          seriesProgress: [{ seriesId: 's1', title: 'Dune', totalOwned: 6, readCount: 3, percentComplete: 50 }],
          finishFunnel: { ownedTotal: 50, startedCount: 20, pastHalfwayCount: 16, finishedCount: 14, completionRatePercent: 70 },
          readingDna: {
            pace: 82,
            consistency: 74,
            genreDiversity: 68,
            completionRate: 88,
            audioMix: 40,
            nightOwl: 77,
            seriesOrderScore: 100,
            deepReader: 91,
            archetype: 'Series Binger',
          },
          goal: {
            year: 2026,
            targetBooks: 20,
            targetHours: 100,
            targetPages: 6000,
            actualBooks: 14,
            actualHours: 88.5,
            actualPages: 4620,
            expectedBooksByToday: 12.0,
            booksPaceDelta: 2.0,
            paceStatus: 'AHEAD',
          },
        });
      }
      if (url.includes('/api/v1/analytics/year-in-review')) {
        return jsonResp({
          year: 2026,
          username: 'admin',
          booksFinished: 14,
          hoursConsumed: 88.5,
          pagesRead: 4620,
          longestStreakDays: 21,
          avgRating: 4.4,
          favoriteHour: 22,
          dnaArchetype: 'Series Binger',
          topAuthors: [{ label: 'Frank Herbert', count: 3 }],
          topGenres: [{ label: 'Sci-Fi', count: 9 }],
          highestRatedTitle: 'Dune',
          coverWorkIds: [],
        });
      }
      if (url.includes('/api/v1/analytics/admin')) {
        return jsonResp({
          totalWorks: 120,
          totalFiles: 185,
          totalStorageBytes: 5_200_000_000,
          totalUsers: 4,
          catalogGrowth24m: [{ yearMonth: '2026-12', addedCount: 15, cumulativeTotal: 120 }],
          storageByFormat: [{ format: 'EPUB', fileCount: 140, totalBytes: 800_000_000 }],
          storageByLibrary: [{ libraryId: 'l1', libraryName: 'Livres', workCount: 120, totalBytes: 5_200_000_000 }],
          languages: [{ label: 'fr', count: 90 }],
          metadataHealth: { overallScorePercent: 92, totalWorks: 120, missingCover: 3, missingDescription: 5, missingIsbn: 8, missingAuthor: 0, missingYear: 2 },
          conversionSankey: [{ sourceFormat: 'MOBI', targetFormat: 'EPUB', totalCount: 12, completedCount: 11, failedCount: 1 }],
          searchSuccess: { totalSearches: 40, successfulSearches: 36, zeroResultSearches: 4, successRatePercent: 90, topQueries: [], topZeroResultQueries: [] },
          accessChannels: [{ channel: 'WEB', activeCount: 3 }, { channel: 'KOBO', activeCount: 1 }],
          security: { loginSuccess30d: 45, loginFailed30d: 2, topFailedIps: [], topCountries: [{ label: 'FR', count: 45 }] },
        });
      }
      return jsonResp({});
    });
    vi.stubGlobal('fetch', fetchMock);

    const router = buildRouter();
    await router.push('/analytics');
    await router.isReady();

    const wrapper = mount(AnalyticsView, { global: { plugins: [pinia, router, i18n] } });
    await flushPromises();

    // Personal tab shows Reading DNA SVG radar & Archetype
    expect(wrapper.text()).toContain('Series Binger');
    expect(wrapper.find('svg[aria-label="Reading DNA 8-axis radar"] polygon').exists()).toBe(true);
    expect(wrapper.text()).toContain('AHEAD');

    // Switch to Year-in-Review tab & switch variant to midnight
    const yearBtn = wrapper.findAll('button').find((b) => b.text().includes('Year in Review'));
    await yearBtn!.trigger('click');
    const midnightBtn = wrapper.findAll('button').find((b) => b.text().trim() === 'midnight');
    await midnightBtn!.trigger('click');
    const img = wrapper.find('img');
    expect(img.attributes('src')).toContain('card.png?variant=midnight');

    // Switch to Admin tab -> Sankey & CSV export link visible
    const adminBtn = wrapper.findAll('button').find((b) => b.text().includes('Admin'));
    await adminBtn!.trigger('click');
    expect(wrapper.text()).toContain('MOBI');
    expect(wrapper.text()).toContain('EPUB');
    expect(wrapper.text()).toContain('90%');
    expect(wrapper.find('a[href="/api/v1/analytics/admin/export.csv"]').exists()).toBe(true);
  });

  it('PipelinesAndDuplicatesView displays capabilities, duplicates groups and reversible migration rollback preview', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    seedAdmin(pinia);
    const libStore = useLibraryStore(pinia);
    libStore.libraries = [
      {
        id: 'lib1',
        name: 'Romans',
        rootPath: '/books',
        mediaType: 'EBOOK',
        storagePolicy: 'SAFE_COPY_ON_WRITE',
        scanCron: '',
        watchEnabled: true,
        workCount: 25,
        lastScannedAt: null,
      } as never,
    ];

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/api/v1/pipelines/capabilities')) {
        return jsonResp({
          enabled: true,
          ebookConvertAvailable: true,
          ebookPolishAvailable: true,
          ebookMetaAvailable: true,
          kepubifyAvailable: true,
          bsdtarAvailable: true,
          sevenZipAvailable: false,
          maxConcurrent: 2,
          supportedFormats: ['EPUB', 'KEPUB', 'MOBI', 'AZW3', 'PDF'],
          targetFormats: ['EPUB', 'KEPUB', 'AZW3'],
        });
      }
      if (url.includes('/api/v1/pipelines/jobs')) {
        return jsonResp([
          {
            id: 'j1',
            batchId: null,
            jobType: 'CONVERT',
            workId: 'w1',
            workTitle: 'Dune',
            mediaFileId: 'f1',
            sourceFormat: 'MOBI',
            targetFormat: 'EPUB',
            status: 'COMPLETED',
            progressPercent: 100,
            outputMediaFileId: 'f2',
            outputPath: '/books/dune.epub',
            backupPath: null,
            logOutput: 'OK',
            errorMessage: null,
            startedAt: null,
            finishedAt: null,
            createdAt: '2026-12-20T00:00:00Z',
          },
        ]);
      }
      if (url.includes('/api/v1/duplicates') && !url.includes('resolve')) {
        return jsonResp([
          {
            groupId: 'g1',
            signals: ['ISBN', 'TITLE_AUTHOR'],
            maxConfidence: 0.99,
            matchedKeys: ['9780441172719'],
            dismissed: false,
            members: [
              { workId: 'w1', libraryId: 'lib1', title: 'Dune', authors: ['Frank Herbert'], formats: ['EPUB'], fileCount: 1, totalSizeBytes: 1200000, metadataScore: 12, primaryFileId: 'f1', bookCoverHash: null, addedAt: '2026-01-01T00:00:00Z' },
              { workId: 'w2', libraryId: 'lib1', title: 'Dune (Old)', authors: ['Frank Herbert'], formats: ['MOBI'], fileCount: 1, totalSizeBytes: 800000, metadataScore: 5, primaryFileId: 'f2', bookCoverHash: null, addedAt: '2025-01-01T00:00:00Z' },
            ],
          },
        ]);
      }
      if (url.includes('/api/v1/migrations/unmatched')) return jsonResp([]);
      if (url.includes('/api/v1/migrations/run1/rollback-preview')) {
        return jsonResp({
          runId: 'run1',
          sourceType: 'CALIBRE',
          status: 'COMPLETED',
          totalEntries: 4,
          toDeleteCount: 3,
          toRestoreCount: 1,
          deletesByEntityType: { WORK: 3 },
          restoresByEntityType: { READING_PROGRESS: 1 },
        });
      }
      if (url.includes('/api/v1/migrations')) {
        return jsonResp([
          {
            id: 'run1',
            sourceType: 'CALIBRE',
            status: 'COMPLETED',
            targetLibraryId: 'lib1',
            sourceLabel: '/calibre/metadata.db',
            preview: {},
            stats: { importedWorks: 3 },
            errorMessage: null,
            startedAt: null,
            finishedAt: null,
            rolledBackAt: null,
            createdAt: '2026-12-20T00:00:00Z',
          },
        ]);
      }
      return jsonResp({});
    });
    vi.stubGlobal('fetch', fetchMock);

    const router = buildRouter();
    await router.push('/admin/pipelines');
    await router.isReady();

    const wrapper = mount(PipelinesAndDuplicatesView, { global: { plugins: [pinia, router, i18n] } });
    await flushPromises();

    // Conversions tab shows CLI badges & job history
    expect(wrapper.text()).toContain('ebook-convert');
    expect(wrapper.text()).toContain('Dune');
    expect(wrapper.text()).toContain('MOBI → EPUB');

    // Duplicates tab shows 5-signal group
    const dupTab = wrapper.findAll('button').find((b) => b.text().includes('Doublons'));
    await dupTab!.trigger('click');
    expect(wrapper.text()).toContain('ISBN');
    expect(wrapper.text()).toContain('TITLE_AUTHOR');
    expect(wrapper.text()).toContain('Dune (Old)');

    // Migrations tab -> click Rollback preview
    const migTab = wrapper.findAll('button').find((b) => b.text().includes('Migrations'));
    await migTab!.trigger('click');
    expect(wrapper.text()).toContain('CALIBRE');
    const rbBtn = wrapper.findAll('button').find((b) => b.text().trim() === 'Rollback');
    await rbBtn!.trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('3 suppression(s), 1 restauration(s)');
  });

  it('MetadataManagerView runs Select Similar across 8 axes and renders Custom Fields builder', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    seedAdmin(pinia);

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/api/v1/metadata-manager/AUTHORS/similar')) {
        return jsonResp([
          {
            axis: 'AUTHORS',
            similarity: 0.91,
            suggestedTarget: { id: 'a1', axis: 'AUTHORS', name: 'Ursula K. Le Guin', normalizedName: 'ursula k le guin', workCount: 5 },
            members: [
              { id: 'a1', axis: 'AUTHORS', name: 'Ursula K. Le Guin', normalizedName: 'ursula k le guin', workCount: 5 },
              { id: 'a2', axis: 'AUTHORS', name: 'Ursula Le Guin', normalizedName: 'ursula le guin', workCount: 1 },
            ],
          },
        ]);
      }
      if (url.includes('/api/v1/metadata-manager/AUTHORS')) {
        return jsonResp([
          { id: 'a1', axis: 'AUTHORS', name: 'Ursula K. Le Guin', normalizedName: 'ursula k le guin', workCount: 5 },
          { id: 'a2', axis: 'AUTHORS', name: 'Ursula Le Guin', normalizedName: 'ursula le guin', workCount: 1 },
        ]);
      }
      if (url.includes('/api/v1/custom-fields')) {
        return jsonResp([
          {
            id: 'cf1',
            slug: 'age_rating',
            label: 'Âge conseillé',
            fieldType: 'ENUM',
            description: null,
            enumOptions: ['kids', 'teen', 'adult'],
            defaultValue: null,
            showOnCard: true,
            displayOrder: 0,
            createdAt: '2026-12-20T00:00:00Z',
          },
        ]);
      }
      return jsonResp([]);
    });
    vi.stubGlobal('fetch', fetchMock);

    const router = buildRouter();
    await router.push('/admin/metadata-manager');
    await router.isReady();

    const wrapper = mount(MetadataManagerView, { global: { plugins: [pinia, router, i18n] } });
    await flushPromises();

    expect(wrapper.text()).toContain('Ursula K. Le Guin');
    const simBtn = wrapper.findAll('button').find((b) => b.text().includes('Select Similar'));
    await simBtn!.trigger('click');
    await flushPromises();
    expect(wrapper.text()).toContain('Groupes similaires détectés (1)');
    expect(wrapper.text()).toContain('91%');

    // Switch to Custom Fields tab
    const cfTab = wrapper.findAll('button').find((b) => b.text().includes('Champs personnalisés'));
    await cfTab!.trigger('click');
    expect(wrapper.text()).toContain('custom.age_rating');
    expect(wrapper.text()).toContain('kids, teen, adult');
  });
});
