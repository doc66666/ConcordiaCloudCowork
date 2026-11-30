// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import MemberPanel, { type WorkspaceMember } from "./MemberPanel";
import { api, ApiError } from "./api";
import type { Role, Workspace } from "./types";
vi.mock("./api", async original => ({ ...(await original<typeof import("./api")>()), api:{request:vi.fn(),currentUserId:()=>"1"} }));
const request = vi.mocked(api.request);
const profiles=(path:string)=>path.split("ids=")[1].split(",").map(id=>({id,displayName:`成员${id}`,email:`user${id}@example.com`}));
const space: Workspace = {id:7,name:"测试空间",description:null,currentUserRole:"OWNER",rowVersion:0};
const member = (userId:number,role:Role):WorkspaceMember => ({id:userId,userId,workspaceId:7,role,status:"ACTIVE",joinedAt:"2026-10-23T00:00:00Z"});
let rows: WorkspaceMember[], current: Workspace;
beforeEach(() => {
  rows=[member(1,"OWNER"),member(2,"ADMIN"),member(3,"EDITOR")]; current={...space};
  request.mockReset(); request.mockImplementation(async path => path.includes("/people?") ? profiles(path) : path==="/workspaces/7" ? current : rows);
  HTMLDialogElement.prototype.showModal=function(){this.setAttribute("open","");};
  HTMLDialogElement.prototype.close=function(){this.removeAttribute("open");};
});
afterEach(cleanup);
const show = (onAccessLost=vi.fn()) => render(<MemberPanel workspace={space} onWorkspace={vi.fn()} onAccessLost={onAccessLost} />);
it("shows members and never offers management of the owner", async () => {
  show(); await screen.findByText("成员1（user1@example.com） · 我");
  expect(screen.queryByRole("button",{name:"移除用户 1"})).toBeNull();
  expect(screen.getByRole("button",{name:"移除用户 2"})).toBeTruthy();
});
it("sends PATCH with only role, then reloads the actual member list",async()=>{
  request.mockImplementation(async(path,options)=>{
    if(options?.method==="PATCH"){ expect(path).toBe("/workspaces/7/members/3"); expect(JSON.parse(String(options.body))).toEqual({role:"VIEWER"}); rows=[...rows.slice(0,2),member(3,"VIEWER")];return rows[2]; }
    return path.includes("/people?")?profiles(path):path==="/workspaces/7"?current:rows;
  });
  const user=userEvent.setup();show();
  await user.click(await screen.findByRole("button",{name:"修改用户 3 的角色"}));
  expect(screen.getByRole("button",{name:"保存角色"})).toHaveProperty("disabled",true);
  await user.selectOptions(screen.getByLabelText("新角色"),"VIEWER");await user.click(screen.getByRole("button",{name:"保存角色"}));
  await screen.findByText(/角色已更新/);
  await waitFor(()=>expect(screen.queryByRole("dialog")).toBeNull());
  expect(screen.getByText(/只读成员 · 有效/)).toBeTruthy();
});
it("requires confirmation, cancellation sends nothing, and successful removal reloads",async()=>{
  request.mockImplementation(async(path,options)=>{if(options?.method==="DELETE"){rows=rows.filter(m=>m.userId!==3);return true;}return path.includes("/people?")?profiles(path):path==="/workspaces/7"?current:rows;});
  const user=userEvent.setup();show();await user.click(await screen.findByRole("button",{name:"移除用户 3"}));
  await user.click(screen.getByRole("button",{name:"取消"}));
  expect(request.mock.calls.some(([,o])=>o?.method==="DELETE")).toBe(false);
  await user.click(screen.getByRole("button",{name:"移除用户 3"}));await user.click(screen.getByRole("button",{name:"确认移除"}));
  await waitFor(()=>expect(screen.queryByText("用户 3")).toBeNull());
  expect(request).toHaveBeenCalledWith("/workspaces/7/members/3",expect.objectContaining({method:"DELETE"}));
});
it("uses fresh ADMIN permissions instead of stale owner props and cannot grant ADMIN",async()=>{
  current={...space,currentUserRole:"ADMIN"};const user=userEvent.setup();show();
  await user.click(await screen.findByRole("button",{name:"修改用户 3 的角色"}));
  expect(screen.queryByRole("button",{name:"移除用户 2"})).toBeNull();
  expect(screen.queryByRole("option",{name:"管理员"})).toBeNull();
  expect(screen.queryByRole("option",{name:"所有者"})).toBeNull();
});
it.each(["EDITOR","VIEWER"] as Role[])("%s can see members without mutation controls",async role=>{
  current={...space,currentUserRole:role};show();await screen.findByText("成员3（user3@example.com）");
  expect(screen.queryByRole("button",{name:/移除用户/})).toBeNull();
  expect(screen.queryByRole("button",{name:/修改用户/})).toBeNull();
});
it("does not replay rejected writes and requires refresh after uncertain/stale permissions",async()=>{
  request.mockImplementation(async(path,options)=>{if(options?.method==="DELETE")throw new ApiError("WORKSPACE_FORBIDDEN",403,"denied");return path.includes("/people?")?profiles(path):path==="/workspaces/7"?current:rows;});
  const user=userEvent.setup();show();await user.click(await screen.findByRole("button",{name:"移除用户 3"}));await user.click(screen.getByRole("button",{name:"确认移除"}));
  expect(await screen.findByRole("alert")).toHaveProperty("textContent",expect.stringContaining("请刷新"));
  expect(request.mock.calls.filter(([,o])=>o?.method==="DELETE")).toHaveLength(1);
  expect(screen.queryByRole("button",{name:/移除用户/})).toBeNull();
});
it("loads the next 50-member page",async()=>{
  request.mockImplementation(async path=>path.includes("/people?")?profiles(path):path==="/workspaces/7"?current:path.endsWith("offset=50")?[member(99,"VIEWER")]:Array.from({length:50},(_,i)=>member(i+1,"EDITOR")));
  const user=userEvent.setup();show();await user.click(await screen.findByRole("button",{name:"加载更多成员"}));
  await screen.findByText("成员99（user99@example.com）");expect(screen.queryByRole("button",{name:"加载更多成员"})).toBeNull();
});
it("leaves an inaccessible workspace without showing stale member data",async()=>{
  request.mockRejectedValue(new ApiError("WORKSPACE_NOT_FOUND",404,"gone"));const lost=vi.fn();show(lost);
  await waitFor(()=>expect(lost).toHaveBeenCalledOnce());expect(screen.queryByText("用户 3")).toBeNull();
});
