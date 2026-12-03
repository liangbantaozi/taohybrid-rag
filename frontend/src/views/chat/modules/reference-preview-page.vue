<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { NEmpty, NSpin } from 'naive-ui';
import { request } from '@/service/request';
import FilePreview from '@/components/custom/file-preview.vue';

defineOptions({ name: 'ReferencePreviewPage' });

const route = useRoute();
const router = useRouter();

const loading = ref(false);
const loadError = ref('');
const fileName = ref('');
const fileMd5 = ref('');
const pageNumber = ref<number | undefined>(undefined);
const pageStart = ref<number | undefined>(undefined);
const pageEnd = ref<number | undefined>(undefined);
const anchorText = ref('');
const retrievalMode = ref<Api.Chat.ReferenceEvidence['retrievalMode']>(null);
const retrievalLabel = ref('');
const retrievalQuery = ref('');
const evidenceSnippet = ref('');
const matchedChunkText = ref('');
const score = ref<number | null>(null);
const chunkId = ref<number | null>(null);
const referenceNumber = ref<number | undefined>(undefined);
const sessionId = ref('');
const previewKey = computed(() => String(route.query.previewKey || ''));
const previewVerified = ref(false);
const evidenceVerified = ref(false);

function readOptionalNumber(value: unknown) {
  const parsed = Number.parseInt(String(value || ''), 10);
  return Number.isNaN(parsed) ? undefined : parsed;
}

function syncFallbackFromQuery() {
  fileName.value = String(route.query.fileName || '');
  fileMd5.value = String(route.query.fileMd5 || '');
  pageNumber.value = readOptionalNumber(route.query.pageNumber);
  pageStart.value = readOptionalNumber(route.query.pageStart);
  pageEnd.value = readOptionalNumber(route.query.pageEnd);
  anchorText.value = String(route.query.anchorText || '');
  retrievalQuery.value = String(route.query.retrievalQuery || '');
  sessionId.value = String(route.query.sessionId || '');
  referenceNumber.value = readOptionalNumber(route.query.referenceNumber);
}

function syncFromStorage() {
  if (!previewKey.value) return false;

  const raw = localStorage.getItem(previewKey.value);
  if (!raw) return false;

  try {
    const payload = JSON.parse(raw) as Partial<Api.Document.ReferenceDetailResponse> & {
      fileName?: string;
      fileMd5?: string;
      pageNumber?: number | null;
      pageStart?: number | null;
      pageEnd?: number | null;
      anchorText?: string | null;
      sessionId?: string | null;
      referenceNumber?: number | null;
    };

    fileName.value = payload.fileName || fileName.value;
    fileMd5.value = payload.fileMd5 || fileMd5.value;
    pageNumber.value = payload.pageNumber || pageNumber.value;
    pageStart.value = payload.pageStart || pageStart.value;
    pageEnd.value = payload.pageEnd || pageEnd.value;
    anchorText.value = payload.anchorText || anchorText.value;
    retrievalMode.value = payload.retrievalMode ?? retrievalMode.value;
    retrievalLabel.value = payload.retrievalLabel || retrievalLabel.value;
    retrievalQuery.value = payload.retrievalQuery || retrievalQuery.value;
    evidenceSnippet.value = payload.evidenceSnippet || evidenceSnippet.value;
    matchedChunkText.value = payload.matchedChunkText || matchedChunkText.value;
    score.value = payload.score ?? score.value;
    chunkId.value = payload.chunkId ?? chunkId.value;
    sessionId.value = payload.sessionId || sessionId.value;
    referenceNumber.value = payload.referenceNumber || referenceNumber.value;
    return true;
  } catch {
    return false;
  }
}

function syncFromDetail(data: Api.Document.ReferenceDetailResponse) {
  fileName.value = data.fileName || fileName.value;
  fileMd5.value = data.fileMd5 || fileMd5.value;
  pageNumber.value = data.pageNumber || pageNumber.value;
  pageStart.value = data.pageStart || pageStart.value;
  pageEnd.value = data.pageEnd || pageEnd.value;
  anchorText.value = data.anchorText || anchorText.value;
  retrievalMode.value = data.retrievalMode ?? null;
  retrievalLabel.value = data.retrievalLabel || '';
  retrievalQuery.value = data.retrievalQuery || '';
  evidenceSnippet.value = data.evidenceSnippet || '';
  matchedChunkText.value = data.matchedChunkText || '';
  score.value = data.score ?? null;
  chunkId.value = data.chunkId ?? null;
}

async function verifyDocumentPreview(isCurrent: () => boolean) {
  const expectedMd5 = fileMd5.value;
  const { error, data } = await request<{ fileName: string; fileMd5: string }>({
    url: '/documents/preview',
    params: {
      fileName: fileName.value,
      fileMd5: expectedMd5 || undefined,
      pageNumber: expectedMd5 ? pageNumber.value : undefined
    }
  });

  if (!isCurrent()) return;

  if (error || !data?.fileName || !data.fileMd5 || (expectedMd5 && data.fileMd5 !== expectedMd5)) {
    loadError.value = '无法验证当前账号是否有权查看此引用';
    return;
  }

  fileName.value = data.fileName;
  fileMd5.value = data.fileMd5;
  evidenceVerified.value = Boolean(expectedMd5);
  previewVerified.value = true;
}

async function loadReferenceDetail(isCurrent: () => boolean) {
  previewVerified.value = false;
  evidenceVerified.value = false;
  loading.value = true;
  loadError.value = '';
  pageStart.value = undefined;
  pageEnd.value = undefined;
  retrievalMode.value = null;
  retrievalLabel.value = '';
  evidenceSnippet.value = '';
  matchedChunkText.value = '';
  score.value = null;
  chunkId.value = null;

  try {
    syncFallbackFromQuery();
    const restoredFromStorage = syncFromStorage();

    if (!(restoredFromStorage && fileMd5.value) && sessionId.value && referenceNumber.value) {
      const { error, data } = await request<Api.Document.ReferenceDetailResponse>({
        url: 'documents/reference-detail',
        params: {
          sessionId: sessionId.value,
          referenceNumber: String(referenceNumber.value)
        }
      });

      if (!isCurrent()) return;

      if (!error && data) syncFromDetail(data);
    }

    if (!fileName.value && !fileMd5.value) return;

    await verifyDocumentPreview(isCurrent);
  } catch {
    if (isCurrent()) loadError.value = '无法验证当前账号是否有权查看此引用';
  } finally {
    if (isCurrent()) loading.value = false;
  }
}

function handleBack() {
  if (window.history.length > 1) {
    router.back();
    return;
  }

  router.push('/chat');
}

watch(
  () => route.query,
  (_, __, onCleanup) => {
    let current = true;
    onCleanup(() => {
      current = false;
    });
    return loadReferenceDetail(() => current);
  },
  { immediate: true }
);
</script>

<template>
  <div class="flex-col gap-4">
    <div v-if="loading" class="preview-page-state">
      <NSpin size="large" />
      <span>正在加载引用详情...</span>
    </div>

    <div v-else-if="!previewVerified" class="preview-page-empty">
      <NEmpty :description="loadError || '没有拿到可预览的引用信息'" />
    </div>

    <div v-else class="preview-page-shell">
      <FilePreview
        :file-name="fileName"
        :file-md5="fileMd5 || undefined"
        :page-number="evidenceVerified ? pageNumber : undefined"
        :page-start="evidenceVerified ? pageStart : undefined"
        :page-end="evidenceVerified ? pageEnd : undefined"
        :anchor-text="evidenceVerified ? anchorText : ''"
        :retrieval-mode="evidenceVerified ? retrievalMode : null"
        :retrieval-label="evidenceVerified ? retrievalLabel : ''"
        :retrieval-query="evidenceVerified ? retrievalQuery : ''"
        :evidence-snippet="evidenceVerified ? evidenceSnippet : ''"
        :matched-chunk-text="evidenceVerified ? matchedChunkText : ''"
        :score="evidenceVerified ? score : null"
        :chunk-id="evidenceVerified ? chunkId : null"
        :visible="true"
        @close="handleBack"
      />
    </div>
  </div>
</template>

<style scoped lang="scss">
.preview-page-state {
  @apply flex min-h-220px flex-col items-center justify-center gap-4 rounded-12px bg-white text-stone-500;
}

.preview-page-empty {
  @apply rounded-12px bg-white py-10;
}

.preview-page-shell {
  @apply flex min-h-0 flex-col gap-3;
}
</style>
