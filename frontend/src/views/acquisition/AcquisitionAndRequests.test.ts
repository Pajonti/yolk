import { describe, it, expect, vi, beforeEach } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createI18n } from 'vue-i18n';
import fr from '@/i18n/locales/fr.json';
import { useAuthStore } from '@/stores/auth';
import InteractiveSearchModal from '@/components/acquisition/InteractiveSearchModal.vue';
import RequestsView from '@/views/acquisition/RequestsView.vue';
import AdminAcquisitionView from '@/views/acquisition/AdminAcquisitionView.vue';

const apiMock = vi.fn();

vi.mock('@/api/client', () => ({
  apiRequest: (...args: unknown[]) => apiMock(...args),
}));

vi.mock('@/stores/realtime', () => ({
  useRealtimeStore: () => ({
    connected: true,
    subscribe: () => () => {},
  }),
}));

function makeI18n() {
  return createI18n({ legacy: false, locale: 'fr', messages: { fr } });
}

describe('Phase 2 Acquisition & Requests UI', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    apiMock.mockReset();
  });

  it('authStore computes acquisitionEnabled, requestsEnabled and isRequesterOnly accurately', () => {
    const auth = useAuthStore();
    auth.publicSettings = { 'acquisition.enabled': false, 'requests.enabled': true };
    auth.user = {
      id: 'u1',
      username: 'alice',
      displayName: 'Alice',
      email: null,
      rolePreset: 'REQUESTER',
      active: true,
      locked: false,
      mustChangePassword: false,
      provisioningMethod: 'LOCAL',
      locale: 'fr',
      theme: 'system',
      themeAccent: 'amber',
      oledDark: false,
      uiFont: 'default',
      permissions: ['CAN_REQUEST'],
      lastSeenAt: null,
      createdAt: '2026-01-01T00:00:00Z',
    };

    expect(auth.acquisitionEnabled).toBe(false);
    expect(auth.requestsEnabled).toBe(true);
    expect(auth.isRequesterOnly).toBe(true);
  });

  it('InteractiveSearchModal renders accepted score breakdown, rejected specs and grabs a release', async () => {
    apiMock.mockImplementation(async (url: string) => {
      if (url.includes('/search')) {
        return {
          workId: 'w1',
          mediaSlot: 'EBOOK',
          accepted: [
            {
              release: {
                indexerId: 'idx1',
                indexerName: 'MockTorznab',
                indexerPriority: 10,
                protocol: 'TORRENT',
                guid: 'g-accepted',
                title: 'Frank Herbert - Dune RETAIL EPUB FR',
                downloadUrl: 'http://127.0.0.1/dune.torrent',
                infoUrl: null,
                infoHash: 'abcd1234',
                sizeBytes: 2_500_000,
                seeders: 42,
                peers: 50,
                freeleech: true,
                publishedAt: null,
                categories: [7020],
                detectedFormat: 'EPUB',
                detectedLanguage: 'fr',
                retail: true,
                unabridged: false,
                abridged: false,
                extractedNarrator: null,
                extractedYear: 1965,
                slskdResult: false,
                slskdUsername: null,
                slskdFilename: null,
              },
              accepted: true,
              isUpgrade: false,
              meetsCutoff: true,
              score: {
                total: 108.5,
                formatScore: 50,
                languageScore: 20,
                editionScore: 10,
                narratorScore: 0,
                yearScore: 8,
                popularityScore: 11.5,
                audioDensityScore: 0,
                identifierMatchScore: 0,
                indexerPriorityScore: 9,
                notes: {},
              },
              rejections: [],
            },
          ],
          rejected: [
            {
              release: {
                indexerId: 'idx1',
                indexerName: 'MockTorznab',
                indexerPriority: 10,
                protocol: 'TORRENT',
                guid: 'g-noise',
                title: 'Dune 2021 1080p WEB-DL x265',
                downloadUrl: 'http://127.0.0.1/noise.torrent',
                infoUrl: null,
                infoHash: null,
                sizeBytes: 4_000_000_000,
                seeders: 100,
                peers: 120,
                freeleech: false,
                publishedAt: null,
                categories: [7020],
                detectedFormat: 'UNKNOWN',
                detectedLanguage: null,
                retail: false,
                unabridged: false,
                abridged: false,
                extractedNarrator: null,
                extractedYear: 2021,
                slskdResult: false,
                slskdUsername: null,
                slskdFilename: null,
              },
              accepted: false,
              isUpgrade: false,
              meetsCutoff: false,
              score: {
                total: 10,
                formatScore: 0,
                languageScore: 0,
                editionScore: 0,
                narratorScore: 0,
                yearScore: 0,
                popularityScore: 10,
                audioDensityScore: 0,
                identifierMatchScore: 0,
                indexerPriorityScore: 0,
                notes: {},
              },
              rejections: [{ spec: 'NonBookNoiseSpec', message: 'Video/software noise' }],
            },
          ],
          debug: {
            workId: 'w1',
            workTitle: 'Dune',
            mediaSlot: 'EBOOK',
            searchedAt: '2026-01-01T00:00:00Z',
            queriesExecuted: [{ level: 1, strategy: 'EXACT_IDENTIFIER', query: '9780441172719' }],
            indexerTraces: [],
            totalRawCount: 2,
            acceptedCount: 1,
            rejectedCount: 1,
          },
        };
      }
      if (url.includes('/grab')) {
        return { delayed: false, downloadId: 'dl-1', state: 'GRABBED', message: 'Grabbed' };
      }
      return {};
    });

    const wrapper = mount(InteractiveSearchModal, {
      props: { open: false, workId: 'w1', workTitle: 'Dune', defaultSlot: 'EBOOK' },
      global: {
        plugins: [makeI18n()],
        stubs: { YDialog: { template: '<div><slot /></div>' } },
      },
    });

    await wrapper.setProps({ open: true });
    await flushPromises();

    expect(wrapper.text()).toContain('Frank Herbert - Dune RETAIL EPUB FR');
    expect(wrapper.text()).toContain('Score 108.5');
    expect(wrapper.text()).toContain('FREELEECH');

    // Expand score breakdown
    await wrapper.find('button[title="Voir le détail du score"]').trigger('click');
    expect(wrapper.text()).toContain('Format: +50');

    // Trigger Grab
    const grabBtn = wrapper.findAll('button').find((b) => b.text().trim() === 'Grab');
    expect(grabBtn).toBeTruthy();
    await grabBtn!.trigger('click');
    await flushPromises();
    expect(apiMock).toHaveBeenCalledWith('/api/v1/acquisition/grab', expect.objectContaining({ method: 'POST' }));
  });

  it('RequestsView searches /api/v1/requests/search and displays format widening button', async () => {
    apiMock.mockImplementation(async (url: string) => {
      if (url === '/api/v1/requests') return [];
      if (url.startsWith('/api/v1/requests/search')) {
        return [
          {
            provider: 'LOCAL',
            foreignId: 'w-dune',
            title: 'Dune',
            authorName: 'Frank Herbert',
            coverUrl: null,
            publishedYear: 1965,
            language: 'fr',
            existingWorkId: 'w-dune',
            existingMediaMode: 'EBOOK',
            alreadyInCatalog: true,
          },
        ];
      }
      if (url === '/api/v1/requests') return { id: 'r1', title: 'Dune', autoApproved: true };
      return [];
    });

    const wrapper = mount(RequestsView, {
      global: { plugins: [makeI18n()] },
    });
    await flushPromises();

    const searchInput = wrapper.find('input[placeholder*="Rechercher un titre"]');
    await searchInput.setValue('Dune');
    await wrapper.findAll('button').find((b) => b.text().includes('Rechercher'))!.trigger('click');
    await flushPromises();

    expect(wrapper.text()).toContain('Déjà en catalogue (EBOOK)');
    expect(wrapper.text()).toContain('Demander format');
  });

  it('AdminAcquisitionView runs 8-step Path Doctor and displays hardlink probe pass', async () => {
    apiMock.mockImplementation(async (url: string) => {
      if (url === '/api/v1/acquisition/clients') {
        return [
          {
            id: 'c1',
            name: 'qBit',
            clientType: 'QBITTORRENT',
            protocol: 'TORRENT',
            host: '127.0.0.1',
            port: 8080,
            useSsl: false,
            urlBase: '',
            username: 'admin',
            hasPassword: true,
            hasApiKey: false,
            ebookCategory: 'yolk-ebooks',
            audiobookCategory: 'yolk-audiobooks',
            comicCategory: 'yolk-comics',
            enableEbook: true,
            enableAudiobook: true,
            enableComic: true,
            removeOnImport: false,
            priority: 10,
            pathRemaps: [],
            enabled: true,
            lastHealthStatus: 'HEALTHY',
            lastHealthCheckedAt: null,
            lastError: null,
          },
        ];
      }
      if (url === '/api/v1/acquisition/clients/c1/path-doctor') {
        return {
          clientId: 'c1',
          clientName: 'qBit',
          clientType: 'QBITTORRENT',
          overallHealthy: true,
          hardlinkSupported: true,
          remoteDownloadDir: '/downloads',
          resolvedLocalDownloadDir: '/downloads',
          checkedLibraryRoot: '/libraries',
          steps: [{ step: 7, code: 'HARDLINK_PROBE', title: 'Real hardlink probe', status: 'PASS', detail: 'identical inode=12345' }],
          suggestedRemap: null,
        };
      }
      return [];
    });

    const wrapper = mount(AdminAcquisitionView, {
      global: {
        plugins: [makeI18n()],
        stubs: { YDialog: { template: '<div v-if="open"><slot /></div>', props: ['open'] } },
      },
    });
    await flushPromises();

    const clientsTab = wrapper.findAll('button').find((b) => b.text().includes('Clients'));
    await clientsTab!.trigger('click');
    await flushPromises();

    const doctorBtn = wrapper.findAll('button').find((b) => b.text().includes('Path Doctor (8'));
    await doctorBtn!.trigger('click');
    await flushPromises();

    expect(wrapper.text()).toContain('HARDLINK ZERO-COPY OK');
    expect(wrapper.text()).toContain('identical inode=12345');
  });
});
