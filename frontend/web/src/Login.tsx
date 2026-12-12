import { useState } from "react";
import { api, errorText } from "./api";
import { Alert, Icon, Logo } from "./components";
import { KineticPrint, prints } from "./KineticPrint";
import "./login.css";

export default function Login({ initialError }: { initialError: string }) {
  const [registering, setRegistering] = useState(false);
  const [displayName, setDisplayName] = useState("");
  const [notice, setNotice] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [error, setError] = useState(initialError);
  const [busy, setBusy] = useState(false);
  const [index, setIndex] = useState(0);
  const [paused, setPaused] = useState(false);
  const step = (by: number) =>
    setIndex((i) => (i + prints.length + by) % prints.length);
  return (
    <main className="login-page" data-registering={registering}>
      <header className="print-head">
        <Logo />
        <p className="auth-switch">
          {registering ? "已有账号？" : "还没有账号？"}
          <button
            type="button"
            disabled={busy}
            aria-label={registering ? "已有账号，返回登录" : "没有账号？注册"}
            onClick={() => {
              setRegistering(!registering);
              setError("");
              setNotice("");
              setPassword("");
              setShowPassword(false);
            }}
          >
            {registering ? "返回登录" : "立即注册"}
            <Icon name="forward" size={19} />
          </button>
        </p>
      </header>
      <div className="print-art" aria-hidden="true">
        <KineticPrint index={index} paused={paused} />
      </div>
      <section className="login-form">
        <div className="login-form-inner" key={String(registering)}>
          <h1>{registering ? "创建账号" : "欢迎回来"}</h1>
          <p className="muted">
            {registering
              ? "创建你的 Concordia 协作账号"
              : "登录你的 Concordia 协作空间"}
          </p>
          <form
            onSubmit={async (e) => {
              e.preventDefault();
              if (busy) return;
              setBusy(true);
              setError("");
              setNotice("");
              try {
                if (registering) {
                  await api.register(email, password, displayName);
                  setRegistering(false);
                  setShowPassword(false);
                  setPassword("");
                  setNotice("注册成功，请登录。邮箱已为你保留。");
                } else {
                  await api.login(email, password);
                }
              } catch (e) {
                setError(errorText(e));
              } finally {
                setBusy(false);
              }
            }}
          >
            {registering && (
              <label>
                显示名称
                <span className="auth-field">
                  <input
                    required
                    maxLength={80}
                    autoComplete="nickname"
                    placeholder="团队成员看到的名字"
                    value={displayName}
                    onChange={(e) => setDisplayName(e.target.value)}
                    disabled={busy}
                  />
                </span>
              </label>
            )}
            <label>
              邮箱
              <span className="auth-field">
                <input
                  type="email"
                  autoComplete="username"
                  placeholder="请输入邮箱地址"
                  required
                  maxLength={254}
                  value={email}
                  onChange={(e) => setEmail(e.target.value)}
                  disabled={busy}
                />
              </span>
            </label>
            <div>
              <label htmlFor="account-password">密码</label>
              <div className="auth-field">
                <input
                  id="account-password"
                  type={showPassword ? "text" : "password"}
                  autoComplete={
                    registering ? "new-password" : "current-password"
                  }
                  placeholder={
                    registering ? "设置 12–128 位密码" : "请输入密码"
                  }
                  required
                  minLength={registering ? 12 : undefined}
                  maxLength={128}
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  disabled={busy}
                />
                <button
                  type="button"
                  className="icon-button"
                  aria-pressed={showPassword}
                  aria-label={showPassword ? "隐藏密码" : "显示密码"}
                  onClick={() => setShowPassword((v) => !v)}
                >
                  <Icon name={showPassword ? "eyeOff" : "eye"} size={20} />
                </button>
              </div>
            </div>
            <Alert message={error} />
            {notice && <p role="status">{notice}</p>}
            <button
              className="primary auth-submit"
              aria-label={registering ? "注册账号" : "登录并进入空间"}
              disabled={busy}
            >
              {busy ? "正在提交…" : registering ? "注册账号" : "登录"}
              <Icon name="forward" size={26} />
            </button>
          </form>
        </div>
      </section>
      <footer className="print-footer">
        <div className="print-player" role="group" aria-label="几何动效控制">
          <button type="button" aria-label="上一幅" onClick={() => step(-1)}>
            <Icon name="arrow" size={16} />
          </button>
          <button
            className="motion-toggle"
            type="button"
            aria-label={paused ? "播放动画" : "暂停动画"}
            onClick={() => setPaused(!paused)}
          >
            <Icon name={paused ? "play" : "pause"} size={14} />
          </button>
          <button type="button" aria-label="下一幅" onClick={() => step(1)}>
            <Icon name="arrow" size={16} />
          </button>
        </div>
        <span className="print-title" aria-live="polite">
          <b>0{index + 1}</b>
          <span>/</span>0{prints.length}
          <i />
          <strong>{prints[index].title}</strong>{" "}
          <span lang="en">{prints[index].name}</span>
        </span>
        <small>© {new Date().getFullYear()} Concordia</small>
      </footer>
    </main>
  );
}
