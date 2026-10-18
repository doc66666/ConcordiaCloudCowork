import { describe, expect, it } from "vitest";
import * as Y from "yjs";
import { encodePosition, readMembers, resolveMembers } from "./presence";

const connectionId = "123e4567-e89b-12d3-a456-426614174000";
const clientInstanceId = "123e4567-e89b-12d3-a456-426614174001";
describe("ephemeral presence", () => {
  it("keeps a cursor attached to shared content when another writer inserts before it", () => {
    const author = new Y.Doc(), reader = new Y.Doc();
    try {
      author.getText("content").insert(0,"abcd");
      Y.applyUpdate(reader,Y.encodeStateAsUpdate(author));
      const members = readMembers([{connectionId,clientInstanceId,userId:"8",
        anchor:encodePosition(author.getText("content"),2),head:encodePosition(author.getText("content"),3)}]);
      expect(resolveMembers(members,reader,connectionId)[0]).toMatchObject({start:2,end:3,self:true});
      reader.getText("content").insert(0,"XYZ");
      expect(resolveMembers(members,reader,connectionId)[0]).toMatchObject({start:5,end:6});
    } finally {author.destroy();reader.destroy();}
  });
  it("keeps unresolved positions and resolves them after the referenced update arrives", () => {
    const writer=new Y.Doc(),reader=new Y.Doc();
    try {
      writer.getText("content").insert(0,"hello");
      const position=encodePosition(writer.getText("content"),2);
      const members=readMembers([{connectionId,clientInstanceId,userId:"8",anchor:position,head:position}]);
      expect(resolveMembers(members,reader,"")[0].start).toBeNull();
      Y.applyUpdate(reader,Y.encodeStateAsUpdate(writer));
      expect(resolveMembers(members,reader,"")[0].start).toBe(2);
    } finally {writer.destroy();reader.destroy();}
  });
  it("does not let malformed cursors or another shared type break the text editor", () => {
    const doc=new Y.Doc();
    try {
      doc.getText("other").insert(0,"secret");
      const members=readMembers([{connectionId,clientInstanceId,userId:"8",anchor:"not base64!",head:"AQ=="}]);
      expect(resolveMembers(members,doc,"")[0]).toMatchObject({start:null,end:null});
      members[0].anchor=members[0].head=encodePosition(doc.getText("other"),1);
      expect(resolveMembers(members,doc,"")[0].start).toBeNull();
    } finally {doc.destroy();}
  });
  it("bounds the snapshot and rejects invalid identities and duplicate connection IDs", () => {
    const row={connectionId,clientInstanceId,userId:"8",anchor:null,head:null};
    expect(readMembers(Array(33).fill(row))).toEqual([]);
    expect(readMembers([row,row,{...row,connectionId:"spoof"},{...row,userId:"<script>"}])).toHaveLength(1);
  });
});
