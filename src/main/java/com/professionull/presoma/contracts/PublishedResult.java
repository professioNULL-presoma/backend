package com.professionull.presoma.contracts;

final class PublishedResult {
    private PublishedResult() {}

    static final String FROM_CONTRACT = """
                FROM contracts c
                LEFT JOIN (
                    contract_reviews r
                    JOIN contract_details d ON d.id = r.contract_detail_id AND d.contract_id = r.contract_id
                     AND d.status = 'ACTIVE' AND d.deleted_at IS NULL AND d.extraction_status = 'COMPLETED'
                )
                  ON r.id = c.published_review_id AND r.contract_id = c.id
                 AND r.status = 'ACTIVE' AND r.deleted_at IS NULL AND r.result_status = 'COMPLETED'
            """;
}
