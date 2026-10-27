
import React from 'react';
import { createRoot } from 'react-dom/client';
import Editor from '../../src/file-editing/FileEditor';
import FileBrowser from '../../src/FileBrowser';
import { api } from '../../src/api';
export async function mount({node, workspaceId, email, password, canEdit}) {
  if(window.editEmail!==email){await api.login(email,password);window.editEmail=email;} window.editRoot?.unmount();
  let host=document.getElementById('edit-test');
  if(!host){document.getElementById('root').style.display='none';host=document.createElement('div');host.id='edit-test';host.style.cssText='position:fixed;inset:0;background:white;font:14px sans-serif';document.body.append(host);}
  window.savedFile=null;window.dirtyFile=false;window.editRoot=createRoot(host);
  window.editRoot.render(<Editor key={node.id} node={node} workspaceId={workspaceId} canEdit={canEdit} onDirty={v=>window.dirtyFile=v} onSaved={n=>window.savedFile=n}/>);
}
export async function mountBrowser({workspace,email,password}) {
  await api.login(email,password);window.editRoot?.unmount();
  const host=document.getElementById('edit-test');window.editRoot=createRoot(host);
  window.editRoot.render(<FileBrowser workspace={workspace}/>);
}