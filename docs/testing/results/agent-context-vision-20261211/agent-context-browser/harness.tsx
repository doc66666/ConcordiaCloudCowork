
import React from 'react'; import {createRoot} from 'react-dom/client';
import AgentPanel from '../../src/agent/AgentPanel'; import {api} from '../../src/api'; import '../../src/styles.css';
api.currentUserId=()=> '11';
createRoot(document.getElementById('root')!).render(<AgentPanel session={{id:11,email:'alice@example.test',displayName:'Alice',accessToken:'fixture',expiresIn:3600}}
 workspace={{id:21,name:'记忆与联网验收',description:null,currentUserRole:'OWNER',rowVersion:0}} close={()=>{}}/>);
