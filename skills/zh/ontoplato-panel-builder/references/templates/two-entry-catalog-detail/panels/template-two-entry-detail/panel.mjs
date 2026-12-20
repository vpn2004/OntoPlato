import { computed } from "vue";
import { mountPanel, usePanelContext, usePanelFormDraft, usePanelOutput } from "@ontomato/sdk/panel";

await mountPanel({
  setup() {
    const { instance, navigateBack } = usePanelContext();
    const selectedKey = computed(() => instance.state.values.value.selected?.primaryKey);
    const status = usePanelOutput("header", "status");
    const ready = computed(() => status.value === "ready");
    const formDraft = usePanelFormDraft("form", { when: ready });
    return { selectedKey, status, ready, formDraft, goBack: () => navigateBack(instance.state.values.value.catalogPath) };
  },
});
