import { expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import KnowledgeAnswerText from "../KnowledgeAnswerText.vue";

it("preserves structured markdown and emits only the supplied versioned evidence", async () => {
  const source = { kind: "passage" as const, id: "p1", documentId: "d1", versionId: "v2", title: "Guide", href: "/episteme?documentId=d1&passageId=p1" };
  const wrapper = mount(KnowledgeAnswerText, {
    props: { content: "- Inspect exits\n- Record findings\n\n```text\nraw_sample\n```\n\n| Item | Value |\n| --- | --- |\n| Exits | 2 |", citations: [{ number: 3, source }] },
    global: { plugins: [createI18n({ legacy: false, locale: "en", messages: {} })] },
  });
  await flushPromises();
  expect(wrapper.findAll("li").map(item => item.text())).toEqual(["Inspect exits", "Record findings"]);
  expect(wrapper.get("pre").text()).toContain("raw_sample");
  expect(wrapper.get("table").text()).toContain("Exits");
  expect(wrapper.find("pre .knowledge-inline-citation").exists()).toBe(false);
  expect(wrapper.find("table .knowledge-inline-citation").exists()).toBe(false);
  await wrapper.get(".knowledge-inline-citation").trigger("click");
  expect(wrapper.emitted("cite")).toEqual([[source]]);
  wrapper.unmount();
});

it("keeps paragraph citations inline without turning ordinary links into evidence", async () => {
  const source = { kind: "fact" as const, id: "f1", title: "Count", href: "/fact/f1" };
  const wrapper = mount(KnowledgeAnswerText, {
    props: { content: "There are **two** records. [Reference](https://example.com)", citations: [{ number: 1, source }] },
    global: { plugins: [createI18n({ legacy: false, locale: "en", messages: {} })] },
  });
  await flushPromises();
  expect(wrapper.get("strong").text()).toBe("two");
  expect(wrapper.get("a").attributes("href")).toBe("https://example.com");
  expect(wrapper.findAll(".knowledge-inline-citation")).toHaveLength(1);
  expect(wrapper.find(".paragraph-node .knowledge-inline-citation").exists()).toBe(true);
  wrapper.unmount();
});
