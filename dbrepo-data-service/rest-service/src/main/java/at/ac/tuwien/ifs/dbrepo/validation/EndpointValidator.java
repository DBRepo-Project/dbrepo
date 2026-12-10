package at.ac.tuwien.ifs.dbrepo.validation;

import at.ac.tuwien.ifs.dbrepo.core.api.database.query.ConditionalDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.FilterDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.FilterTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.JoinDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.OrderDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.SubsetDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.AccessType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.PaginationException;
import at.ac.tuwien.ifs.dbrepo.core.exception.QueryMalformedException;
import at.ac.tuwien.ifs.dbrepo.utils.AuthUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.security.Principal;
import java.util.List;

@Slf4j
@Component
public class EndpointValidator {

    public void validateDataParams(Long page, Long size) throws PaginationException {
        log.trace("validate data params, page={}, size={}", page, size);
        if ((page == null && size != null) || (page != null && size == null)) {
            log.error("Failed to validate page and/or size number, either both are present or none");
            throw new PaginationException(page == null ? "page" : "size", "must be supplied together with its pagination partner");
        }
        if (page != null && page < 0) {
            log.error("Failed to validate page number, is lower than zero");
            throw new PaginationException("page", "must be zero or greater");
        }
        if (size != null && size <= 0) {
            log.error("Failed to validate size number, is lower or equal than zero");
            throw new PaginationException("size", "must be greater than zero");
        }
    }

    public void validateDataSortParams(String sortColumn, String sortDirection) throws PaginationException {
        log.trace("validate data sort params, sortColumn={}, sortDirection={}", sortColumn, sortDirection);
        if (sortColumn != null && !StringUtils.hasText(sortColumn)) {
            log.error("Failed to validate sort column, must not be blank");
            throw new PaginationException("sortColumn", "must not be blank");
        }
        if (!StringUtils.hasText(sortColumn) && sortDirection != null) {
            log.error("Failed to validate sort column and/or sort direction, either both are present or none");
            throw new PaginationException(sortColumn == null ? "sortColumn" : "sortDirection", "sortColumn and sortDirection must be supplied together");
        }
        if (StringUtils.hasText(sortColumn) && sortDirection == null) {
            log.error("Failed to validate sort column and/or sort direction, either both are present or none");
            throw new PaginationException(sortColumn == null ? "sortColumn" : "sortDirection", "sortColumn and sortDirection must be supplied together");
        }
        if (sortDirection != null && !sortDirection.equals("asc") && !sortDirection.equals("desc")) {
            log.error("Failed to validate sort direction, must be asc or desc");
            throw new PaginationException("sortDirection", "must be asc or desc");
        }
    }

    public void validateSubsetParams(SubsetDto subset) throws QueryMalformedException {
        if (subset == null) throw new QueryMalformedException("body", "a query is required");
        if (subset.getOrders() != null) {
            int i = 0;
            for (OrderDto order : subset.getOrders()) {
                if (order == null || order.getColumnId() == null)
                    throw new QueryMalformedException("orders[" + i + "].column_id", "is required");
                i++;
            }
        }
        if (subset.getJoins() != null) {
            int i = 0;
            for (JoinDto join : subset.getJoins()) {
                String path = "joins[" + i++ + "]";
                if (join == null) throw new QueryMalformedException(path, "must be an object");
                if (join.getType() == null) throw new QueryMalformedException(path + ".type", "is required");
                if (join.getDatasourceId() == null) throw new QueryMalformedException(path + ".datasource_id", "is required");
                if (join.getConditionals() == null) throw new QueryMalformedException(path + ".conditionals", "is required");
                int j = 0;
                for (ConditionalDto conditional : join.getConditionals()) {
                    String pair = path + ".conditionals[" + j++ + "]";
                    if (conditional == null || conditional.getColumnId() == null)
                        throw new QueryMalformedException(pair + ".column_id", "is required");
                    if (conditional.getForeignColumnId() == null)
                        throw new QueryMalformedException(pair + ".foreign_column_id", "is required");
                }
            }
        }
        List<FilterDto> filters = subset.getFilters();
        if (filters == null) return;
        for (int i = 0; i < filters.size(); i++) {
            FilterDto filter = filters.get(i);
            String path = "filters[" + i + "]";
            if (filter == null || filter.getType() == null)
                throw new QueryMalformedException(path + ".type", "is required");
            if ((i % 2 == 0) != (filter.getType() == FilterTypeDto.WHERE))
                throw new QueryMalformedException(path + ".type", "alternate WHERE filters with AND or OR");
            if (filter.getType() == FilterTypeDto.WHERE) {
                if (filter.getColumnId() == null)
                    throw new QueryMalformedException(path + ".column_id", "is required for a WHERE filter");
                if (filter.getOperatorId() == null)
                    throw new QueryMalformedException(path + ".operator_id", "is required for a WHERE filter");
            } else if (i == filters.size() - 1) {
                throw new QueryMalformedException(path + ".type", "a connector must be followed by a WHERE filter");
            }
        }
    }

    public void validateOnlyAccess(Database database, Principal principal) throws NotAllowedException {
        if (principal == null) {
            throw new NotAllowedException("No principal provided");
        }
        if (AuthUtil.isSystem(principal)) {
            log.trace("user {} is internal: no access needed", AuthUtil.getUsername(principal));
            return;
        }
        if (database.getAccesses()
                .stream()
                .noneMatch(a -> a.getUsername().equals(AuthUtil.getUsername(principal)))) {
            log.error("No access found for user {} to database: {}", AuthUtil.getUsername(principal), database.getInternalName());
            throw new NotAllowedException("No access found");
        }
    }

    public void validateOnlyWriteAccess(Database database, Table table, Principal principal)
            throws NotAllowedException {
        validateOnlyAccess(database, principal);
        if (database.getAccesses()
                .stream()
                .anyMatch(a -> a.getType().equals(AccessType.WRITE_OWN) &&
                        table.getOwnedBy().equals(AuthUtil.getUsername(principal)) &&
                        a.getUsername().equals(AuthUtil.getUsername(principal)))) {
            return;
        }
        if (database.getAccesses()
                .stream()
                .noneMatch(a -> a.getType().equals(AccessType.WRITE_ALL) &&
                        a.getUsername().equals(AuthUtil.getUsername(principal)))) {
            log.error("No write access found for user {} to database: {}", AuthUtil.getUsername(principal), database.getInternalName());
            throw new NotAllowedException("No write access found");
        }
    }


}
