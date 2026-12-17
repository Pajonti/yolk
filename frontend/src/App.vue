<script setup lang="ts">
import { onMounted } from 'vue';
import { RouterView } from 'vue-router';
import YToastContainer from '@/components/ui/YToastContainer.vue';
import PersistentAudioPlayer from '@/components/audio/PersistentAudioPlayer.vue';
import { useThemeStore } from '@/stores/theme';

const themeStore = useThemeStore();

onMounted(() => {
  themeStore.init();
});
</script>

<template>
  <RouterView />
  <PersistentAudioPlayer />
  <YToastContainer />
</template>
