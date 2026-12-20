package com.zifang.z.search.web;

import org.springframework.http.HttpStatus;
import com.zifang.util.core.lang.StringUtil;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
public class ConsoleController {
    private final SearchProperties props;

    public ConsoleController(SearchProperties props) {
        this.props = props;
    }

    @GetMapping("/console")
    public ResponseEntity<Void> console() {
        String base = StringUtil.trimToEmpty(props.getBasePath());
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!base.isEmpty() && !base.startsWith("/")) {
            base = "/" + base;
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(base + "/console/index.html")).build();
    }
}
