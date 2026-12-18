package baocup.builder.client;

import baocup.builder.agent.*;
import baocup.builder.util.Json;
import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import static baocup.builder.client.BuilderRegression.check;

final class McpRegression {
    private static JsonObject obj(String json) { return JsonParser.parseString(json).getAsJsonObject(); }
    private static void accepts(String tool,String json,boolean valid) {
        check((ToolCatalog.validate(tool,obj(json))==null)==valid,tool+" "+json);
    }

    static void run() throws Exception {
        accepts("read_state","{detail:compact}",true);
        accepts("read_state","{detail:region}",false);
        accepts("get_report","{detailRef:a,limit:16385}",false);
        accepts("claim_bounds","{agentId:tester,bounds:[0,0,0,1,2,3.14]}",false);
        accepts("place_blocks","{blocks:[[0,10,0,stone],[2,3,5,oak_log,'axis=x']]}",true);
        accepts("place_blocks","{blocks:[[0,10,0,stone],[2,3.3,5,oak_log]]}",false);
        accepts("place_blocks","{blocks:[[0,0,0,2]]}",false);
        accepts("remove_blocks","{blocks:[[0,0,1.5]]}",false);
        accepts("capture","{cameras:[{x:1,y:2,z:3,lookAt:[1,2]}]}",false);
        accepts("capture","{cameras:[{x:1,y:2,z:3,lookAt:[1,2,3],fov:110}]}",true);
        accepts("capture","{terrainBudget:300001}",false);
        accepts("validate_build","{maxComponents:0}",false);
        accepts("build_component","{type:stair,from:{x:0,y:3,z:1},to:[2,1,1]}",true);
        accepts("build_component","{type:stair,from:[0,3],to:[2,1,1]}",false);
        accepts("build_component","{type:arch,center:[1,2]}",false);
        accepts("build_component","{type:wall,path:[[1,2],[3,4]],gates:[[1,2,3]]}",false);
        accepts("submit_build","{expectedWorldHash:x}",false);
        accepts("submit_build","{expectedRevision:5000000000}",true);
        accepts("submit_build","{expectedRevision:9223372036854775808}",false);
        accepts("check_access","{start:[0,1,0],targets:[{pos:[1,2,3],kind:bed},[1,2,3]]}",true);
        accepts("check_access","{start:[0,1,0],targets:[{pos:[1,2,3.1]}]}",false);
        accepts("set_project_plan","{projectId:p,regions:[{taskId:a}]}",false);
        for (var example : ToolCatalog.help("build_component").getAsJsonArray("examples"))
            accepts("build_component",example.toString(),true);
        var routes = obj("{pass:false,routes:[{result:PASS},{result:PASS},{result:PASS},{result:FAIL,reason:HEADROOM}]}");
        check(ToolResults.failed("check_access",routes) && ToolResults.summary("check_access",routes)
                .getAsJsonArray("routes").get(0).getAsJsonObject().has("reason"),"failure sample retained");
        check(!ToolResults.failed("reconcile",obj("{result:INCOMPLETE,truncated:true,nextCursor:'1'}"))
                && ToolResults.failed("reconcile",obj("{result:INCOMPLETE,truncated:true,unloaded:1,nextCursor:'1'}")),
                "page / actual missing coverage");
        var reports = new ToolResults.Reports();
        var denied = reports.project("get_build_status","alice|v1",obj(
                "{phase:REJECTED,commitId:c,requestId:r,accepted:0,rejected:1,code:DENIED}"));
        check(denied.get("accepted").getAsInt()==0 && denied.has("requestId")
                && !denied.get("ok").getAsBoolean(),"拒收时保留接收数和请求编号");
        var seams = reports.project("review_build","alice|v1",obj(
                "{pass:false,seams:[{verdict:PASS},{verdict:PASS},{verdict:PASS},{verdict:GAP}]}"));
        check(seams.getAsJsonArray("seams").get(0).getAsJsonObject().get("verdict").getAsString().equals("GAP")
                && seams.has("detailRef"),"摘要优先断缝");
        check(ToolResults.failed("place_blocks",obj("{partial:true}")) &&
                ToolResults.failed("submit_admission",obj("{allowed:false}")), "明确映射部分成功和拒收");
        var full = obj("{value:'example ⛏ 😀',body:[1,2,3]}");
        String ref = reports.save("alice|v1",full);
        var page = obj("{limit:2,offset:0}");
        page.addProperty("detailRef",ref);
        check(reports.page("alice|v2",page).has("error"),"report version isolation");
        check(reports.page("bob|v1",page).has("error"),"report owner isolation");
        StringBuilder reconstructed = new StringBuilder();
        while (true) {
            var part = reports.page("alice|v1",page);
            reconstructed.append(part.get("text").getAsString());
            if (!part.get("hasMore").getAsBoolean()) break;
            page.add("offset",part.get("nextOffset"));
        }
        check(obj(reconstructed.toString()).equals(full),"unicode pagination");
        reports.clear();
        check(reports.page("alice|v1",page).has("error"),"cleared report");
        testHttp();
    }

    private static void testHttp() throws Exception {
        var server = new McpServer("",ToolCatalog::list,(name,args)-> {
            JsonObject invalid = ToolCatalog.validate(name,args);
            if (invalid!=null) return invalid;
            return switch(name) {
                case "get_capabilities" -> ToolCatalog.capabilities();
                case "validate_build" -> obj("{valid:false,errors:['blocked']}");
                case "review_build" -> obj("{result:INCOMPLETE,pass:false}");
                case "submit_admission" -> CommitProtocol.admission(args.get("requestedBlocks").getAsInt(),0,10,false,0);
                default -> obj("{error:'业务失败'}");
            };
        });
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            server.start("127.0.0.1",0);
            URI url = URI.create("http://127.0.0.1:"+server.port()+"/mcp");
            var init = post(client,url,obj("{jsonrpc:'2.0',method:initialize,id:0}").toString());
            check(init.statusCode()==200 && init.headers().firstValue("Mcp-Session-Id").isPresent()
                    && obj(init.body()).getAsJsonObject("result").has("instructions"),"initialize");
            check(post(client,url,obj("{jsonrpc:'2.0',method:'notifications/initialized'}").toString()).statusCode()==202,
                    "notification no response");
            var list = post(client,url,obj("{jsonrpc:'2.0',method:'tools/list',id:1}").toString());
            check(obj(list.body()).getAsJsonObject("result").get("tools").equals(ToolCatalog.list()),"tools/list");
            var shortList = post(client,url,obj("{jsonrpc:'2.0',method:'tools/list',params:{detail:summary},id:2}").toString());
            check(shortList.body().length()<list.body().length()/2,"deferred discovery");
            for (String name : new String[]{"get_capabilities","validate_build","review_build","agent_leave","submit_admission","read_world"}) {
                var rpc = obj("{jsonrpc:'2.0',id:3,method:'tools/call',params:{_meta:{structuredContent:true},arguments:{}}}");
                var params = rpc.getAsJsonObject("params");
                params.addProperty("name",name);
                if (name.equals("submit_admission")) params.getAsJsonObject("arguments").addProperty("requestedBlocks",11);
                JsonObject result = obj(post(client,url,rpc.toString()).body()).getAsJsonObject("result");
                var text = obj(result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());
                check(result.get("isError").getAsBoolean()!=name.equals("get_capabilities") &&
                        result.get("structuredContent").equals(text),"structured result "+name);
                if (name.equals("submit_admission")) check("SPLIT_REQUIRED".equals(Json.str(text,"code","")),"error code");
            }
            for (var problem : new String[][]{{"{","-32700"},{"[]","-32600"},
                    {obj("{jsonrpc:'2.0',method:'tools/call',params:{arguments:2},id:4}").toString(),"-32602"},
                    {obj("{jsonrpc:'2.0',method:unknown,id:4}").toString(),"-32601"}}) {
                var response = obj(post(client,url,problem[0]).body());
                check(response.getAsJsonObject("error").get("code").getAsString().equals(problem[1]),"JSON-RPC "+problem[1]);
            }
        } finally { server.stop(); }
    }

    private static HttpResponse<String> post(HttpClient client,URI url,String body) throws Exception {
        return client.send(HttpRequest.newBuilder(url).header("Content-Type","application/json")
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
