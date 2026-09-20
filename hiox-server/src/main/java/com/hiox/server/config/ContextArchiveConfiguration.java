package com.hiox.server.config;

import com.hiox.agent.context.ContextTokenCounter;
import com.hiox.agent.context.archive.ContextArchive;
import com.hiox.agent.context.archive.FileContextArchive;
import com.hiox.storage.mysql.MySqlContextArchive;
import com.hiox.storage.mysql.MySqlDatabase;
import com.hiox.storage.mysql.mapper.ContextArchiveMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;

@Configuration
public class ContextArchiveConfiguration {
    @Bean
    @ConditionalOnMissingBean(ContextArchive.class)
    public ContextArchive contextArchive(ObjectProvider<MySqlDatabase> mysql,
                                         ObjectProvider<ContextArchiveMapper> mapper,
                                         ObjectProvider<TransactionTemplate> transactions,
                                         @Value("${hiox.context.archive-dir:data/context-archive}") String directory) {
        if (mysql.getIfAvailable() != null) {
            return new MySqlContextArchive(mapper.getObject(), transactions.getObject());
        }
        return new FileContextArchive(Path.of(directory));
    }

    @Bean
    @ConditionalOnMissingBean(ContextTokenCounter.class)
    public ContextTokenCounter contextTokenCounter() {
        return ContextTokenCounter.estimated();
    }
}
