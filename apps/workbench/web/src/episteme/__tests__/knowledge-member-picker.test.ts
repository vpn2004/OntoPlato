import { afterEach, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import ElementPlus from "element-plus";
import KnowledgeMemberPicker from "../KnowledgeMemberPicker.vue";

vi.mock("@ontomato/platform-auth", () => ({ getToken: () => null, getApiKey: () => null, getUserInfo: () => ({ userId: "self", userName: "Current reader" }) }));
let wrapper: VueWrapper | undefined;
afterEach(() => { wrapper?.unmount(); document.body.innerHTML = ""; vi.unstubAllGlobals(); });
function render(id: string) {
  wrapper = mount(KnowledgeMemberPicker, { attachTo: document.body, props: { modelValue: id }, global: { plugins: [ElementPlus, createI18n({ legacy: false, locale: "en", messages: {} })] } });
}

it("resolves a saved owner separately from search results and saves the chosen member ID", async () => {
  const fetcher = vi.fn(async (_path: string, init: RequestInit) => {
    const request = JSON.parse(String(init.body));
    return Response.json({ options: request.ids ? [{ id: request.ids[0], name: "Original owner", kind: "member" }] : [{ id: "920000000002", name: "New owner", kind: "member" }] });
  });
  vi.stubGlobal("fetch", fetcher);
  render("920000000001"); await flushPromises();
  expect(wrapper!.text()).toContain("Original owner");
  expect(wrapper!.text()).not.toContain("920000000001");
  expect(wrapper!.emitted("update:modelValue")).toBeUndefined();
  await wrapper!.get(".el-select__wrapper").trigger("click"); await flushPromises();
  const options = Array.from(document.querySelectorAll<HTMLElement>(".el-select-dropdown__item"));
  options.find(option => option.textContent?.includes("New owner"))!.click(); await flushPromises();
  expect(wrapper!.emitted("update:modelValue")?.[0]).toEqual(["920000000002"]);
});

it("keeps the owner ID intact when name resolution fails and exposes search retry", async () => {
  vi.stubGlobal("fetch", vi.fn().mockRejectedValue(new TypeError("Network unavailable")));
  render("920000000001"); await flushPromises();
  expect(wrapper!.text()).not.toContain("920000000001");
  expect(wrapper!.emitted("update:modelValue")).toBeUndefined();
  await wrapper!.get(".el-select__wrapper").trigger("click"); await flushPromises();
  expect(wrapper!.find('[role="alert"]').exists()).toBe(true);
  expect(wrapper!.getComponent({ name: "ElSelect" }).props("modelValue")).toBe("920000000001");
});

it("ignores an old name response after the selected owner changes", async () => {
  let resolve!: (value: Response) => void;
  vi.stubGlobal("fetch", vi.fn()
    .mockImplementationOnce(() => new Promise<Response>(done => { resolve = done; }))
    .mockResolvedValueOnce(Response.json({ options: [{ id: "new", name: "New owner", kind: "member" }] })));
  render("old");
  await wrapper!.setProps({ modelValue: "new" }); await flushPromises();
  resolve(Response.json({ options: [{ id: "old", name: "Old owner", kind: "member" }] })); await flushPromises();
  expect(wrapper!.text()).toContain("New owner");
  expect(wrapper!.text()).not.toContain("Old owner");
});
