import { computed } from "vue";
import { mountPanel, panelAddress, usePanelContext } from "@ontomato/sdk/panel";

await mountPanel({
  setup() {
    const { instance, navigate } = usePanelContext();
    function openDetail({ primaryKey }) {
      return navigate(panelAddress(instance.state.values.value.detailPath, { selected: primaryKey }));
    }
    const creating = computed({
      get: () => instance.state.values.value.creating,
      set: (open) => instance.state.set("creating", open),
    });
    function onCreated(target) {
      creating.value = false;
      if (target.primaryKey !== null) return openDetail(target);
    }
    return { openDetail, creating, onCreated };
  },
});
