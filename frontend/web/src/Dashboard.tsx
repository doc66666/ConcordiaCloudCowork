import { SpaceMark } from "./SpaceMark";
import { useState } from "react";
import { Icon } from "./components";
import type { Workspace } from "./types";

const roleLabels = {
  OWNER: "所有者",
  ADMIN: "管理员",
  EDITOR: "编辑者",
  VIEWER: "只读成员",
};

type DashboardProps = {
  spaces: Workspace[];
  loading: boolean;
  hasMore: boolean;
  beginCreate: () => void;
  open: (space: Workspace) => void;
  refresh: () => void;
  loadMore: () => void;
};

export default function Dashboard({
  spaces,
  loading,
  hasMore,
  beginCreate,
  open,
  refresh,
  loadMore,
}: DashboardProps) {
  const [query, setQuery] = useState("");
  const [list, setList] = useState(false);
  const [filter, setFilter] = useState("全部");
  const term = query.trim().toLowerCase();
  const results = spaces.filter((s) => {
    if (filter === "我创建的" && s.currentUserRole !== "OWNER") return false;
    if (filter === "我加入的" && s.currentUserRole === "OWNER") return false;
    return (
      s.name.toLowerCase().includes(term) ||
      s.description?.toLowerCase().includes(term)
    );
  });
  return (
    <main className="workspace-home">
      <div className="dashboard">
        <section className="page-heading">
          <h1>
            协作空间
            <sup>
              {spaces.length}
              {hasMore ? "+" : ""}
            </sup>
          </h1>
          {spaces.length > 0 && (
            <button className="primary" onClick={beginCreate}>
              <Icon name="plus" />
              新建协作空间
            </button>
          )}
        </section>
        {spaces.length > 0 && (
          <header className="dashboard-tools">
            <div className="filters" role="group" aria-label="空间归属">
              {["全部", "我创建的", "我加入的"].map((f) => (
                <button
                  key={f}
                  aria-pressed={filter === f}
                  onClick={() => setFilter(f)}
                >
                  {f}
                </button>
              ))}
            </div>
            <div className="space-filter">
              <Icon name="search" size={17} />
              <input
                type="search"
                aria-label="筛选已加载空间"
                placeholder={hasMore ? "筛选已加载空间" : "搜索空间"}
                value={query}
                onChange={(e) => setQuery(e.target.value)}
              />
            </div>
            <button
              className="icon-button"
              aria-label="刷新"
              title="刷新空间"
              disabled={loading}
              onClick={refresh}
            >
              <Icon name="refresh" />
            </button>
            <div className="view-options" role="group" aria-label="空间布局">
              <button
                className="icon-button"
                aria-label="卡片视图"
                title="卡片视图"
                aria-pressed={!list}
                onClick={() => setList(false)}
              >
                <Icon name="grid" size={16} />
              </button>
              <button
                className="icon-button"
                aria-label="列表视图"
                title="列表视图"
                aria-pressed={list}
                onClick={() => setList(true)}
              >
                <Icon name="list" size={17} />
              </button>
            </div>
          </header>
        )}
        <div className={list ? "space-list" : "workspace-grid"}>
          {results.map((space) => (
            <button
              key={space.id}
              className="workspace-card"
              onClick={() => open(space)}
            >
              <SpaceMark seed={space.id} />
              <span className="role-badge">
                {roleLabels[space.currentUserRole] ?? space.currentUserRole}
              </span>
              <strong className="ellipsis">{space.name}</strong>
              <span className="space-description ellipsis">
                {space.description || "暂无描述"}
              </span>
              <Icon name="forward" />
            </button>
          ))}
        </div>
        {loading ? (
          <p className="loading" role="status">
            正在加载空间…
          </p>
        ) : (
          !results.length && (
            <div className="home-empty">
              {term || filter !== "全部" ? (
                <>
                  <Icon name="search" size={32} />
                  <h3>没有匹配的空间</h3>
                  <button
                    className="text-button"
                    onClick={() => {
                      setQuery("");
                      setFilter("全部");
                    }}
                  >
                    清除筛选
                  </button>
                </>
              ) : (
                <>
                  <SpaceMark seed={0} />
                  <h3>创建你的第一个空间</h3>
                  <p>创建空间后就可以上传文件、编写文档和邀请成员。</p>
                  <button className="primary" onClick={beginCreate}>
                    <Icon name="plus" size={16} />
                    新建协作空间
                  </button>
                </>
              )}
            </div>
          )
        )}
        {hasMore && (
          <button
            className="secondary load-spaces"
            disabled={loading}
            onClick={loadMore}
          >
            加载更多空间
          </button>
        )}
      </div>
    </main>
  );
}
