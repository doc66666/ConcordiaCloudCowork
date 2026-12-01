package com.concordia.cloudcowork.core.file.controller;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.file.service.FileService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/files")
public class FileController {
    private final FileService files;
    public FileController(FileService files) { this.files=files; }

    @PostMapping(consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<DocumentNode> upload(@PathVariable long workspaceId,
            @RequestParam(required=false) Long parentId,@RequestPart("file") MultipartFile file,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(files.upload(Long.parseLong(jwt.getSubject()),workspaceId,parentId,file));
    }

    @GetMapping("/{nodeId}/content")
    public ResponseEntity<Resource> download(@PathVariable long workspaceId,@PathVariable long nodeId,
            @RequestParam(required=false) Long rowVersion,
            @RequestParam(required=false) Long maxBytes,
            @AuthenticationPrincipal Jwt jwt) throws IOException {
        Resource file=files.download(Long.parseLong(jwt.getSubject()),workspaceId,nodeId,rowVersion,maxBytes);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(file.contentLength())
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
                        .filename(file.getFilename(),StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL,"no-store")
                .header("X-Content-Type-Options","nosniff").body(file);
    }

    @GetMapping("/{nodeId}")
    public ApiResponse<DocumentNode> metadata(@PathVariable long workspaceId,@PathVariable long nodeId,@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(files.metadata(Long.parseLong(jwt.getSubject()),workspaceId,nodeId));
    }

    @PutMapping(value="/{nodeId}/content",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<DocumentNode> replace(@PathVariable long workspaceId,@PathVariable long nodeId,
            @RequestParam long rowVersion,@RequestParam UUID leaseToken,
            @RequestPart("file") MultipartFile file,@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(files.replace(Long.parseLong(jwt.getSubject()),workspaceId,nodeId,rowVersion,leaseToken,file));
    }
}
