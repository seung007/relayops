function queryTerms(query) {
  return String(query || '')
    .normalize('NFKC')
    .toLocaleLowerCase('ko-KR')
    .match(/[\p{L}\p{N}]+/gu) || [];
}

function toFtsQuery(query) {
  return [...new Set(queryTerms(query))]
    .map((term) => `"${term.replaceAll('"', '""')}"`)
    .join(' OR ');
}

export function splitPolicyContent(content) {
  const paragraphs = String(content || '')
    .split(/\n\s*\n/)
    .map((part) => part.trim())
    .filter(Boolean);
  return paragraphs.length ? paragraphs : [];
}

export function rebuildPolicyIndex(db, { organizationId = 1 } = {}) {
  const versions = db.prepare(`
    SELECT pv.id AS policyVersionId, pv.version, pv.effective_from AS effectiveFrom,
           pd.id AS documentId, pd.title, pd.document_type AS documentType, pv.content
    FROM policy_versions pv
    JOIN policy_documents pd ON pd.id = pv.policy_document_id
    WHERE pd.organization_id = ?
  `).all(organizationId);

  const removeChunks = db.prepare('DELETE FROM policy_chunks WHERE organization_id = ?');
  const removeIndex = db.prepare('DELETE FROM policy_chunks_fts WHERE organization_id = ?');
  const insertChunk = db.prepare(`
    INSERT INTO policy_chunks
      (organization_id, policy_version_id, chunk_key, title, document_type, content, source_ref)
    VALUES (?, ?, ?, ?, ?, ?, ?)
  `);
  const insertIndex = db.prepare(`
    INSERT INTO policy_chunks_fts
      (chunk_id, organization_id, policy_version_id, title, document_type, content)
    VALUES (?, ?, ?, ?, ?, ?)
  `);

  db.exec('BEGIN IMMEDIATE');
  try {
    removeIndex.run(organizationId);
    removeChunks.run(organizationId);
    let count = 0;
    for (const policy of versions) {
      const chunks = splitPolicyContent(policy.content);
      chunks.forEach((content, index) => {
        const chunkKey = `section-${index + 1}`;
        const sourceRef = `policy://${policy.documentId}/versions/${policy.version}#${chunkKey}`;
        const inserted = insertChunk.run(
          organizationId,
          policy.policyVersionId,
          chunkKey,
          policy.title,
          policy.documentType,
          content,
          sourceRef
        );
        insertIndex.run(
          Number(inserted.lastInsertRowid),
          organizationId,
          policy.policyVersionId,
          policy.title,
          policy.documentType,
          content
        );
        count += 1;
      });
    }
    db.exec('COMMIT');
    return count;
  } catch (error) {
    db.exec('ROLLBACK');
    throw error;
  }
}

export function searchPolicies(db, { organizationId = 1, query, limit = 3, asOf = null } = {}) {
  const ftsQuery = toFtsQuery(query);
  if (!ftsQuery) return [];
  const safeLimit = Math.max(1, Math.min(Number(limit) || 3, 10));
  const effectiveDate = asOf || new Date().toISOString().slice(0, 10);
  return db.prepare(`
    SELECT pc.id AS chunkId, pc.title, pc.document_type AS documentType,
           pc.content AS evidence, pc.source_ref AS sourceRef,
           pv.version, pv.effective_from AS effectiveFrom,
           bm25(policy_chunks_fts, 0.0, 0.0, 0.0, 4.0, 2.0, 1.0) AS score
    FROM policy_chunks_fts
    JOIN policy_chunks pc ON pc.id = CAST(policy_chunks_fts.chunk_id AS INTEGER)
    JOIN policy_versions pv ON pv.id = pc.policy_version_id
    WHERE policy_chunks_fts MATCH ?
      AND pc.organization_id = ?
      AND pv.status = 'APPROVED'
      AND date(pv.effective_from) <= date(?)
    ORDER BY score, pv.effective_from DESC, pc.id
    LIMIT ?
  `).all(ftsQuery, organizationId, effectiveDate, safeLimit);
}

export function evaluatePolicySearch(db, cases, { organizationId = 1, k = 3, asOf = null } = {}) {
  const results = cases.map((testCase) => {
    const matches = searchPolicies(db, {
      organizationId,
      query: testCase.query,
      limit: k,
      asOf
    });
    const retrievedTypes = matches.map((match) => match.documentType);
    const passed = testCase.expectedDocumentType == null
      ? matches.length === 0
      : retrievedTypes.includes(testCase.expectedDocumentType);
    return { ...testCase, passed, retrievedTypes, topSource: matches[0]?.sourceRef || null };
  });
  const answerable = results.filter((item) => item.expectedDocumentType != null);
  const noAnswer = results.filter((item) => item.expectedDocumentType == null);
  const top1Accuracy = answerable.length
    ? answerable.filter((item) => item.retrievedTypes[0] === item.expectedDocumentType).length / answerable.length
    : 1;
  const recallAtK = answerable.length
    ? answerable.filter((item) => item.passed).length / answerable.length
    : 1;
  const retrievedForAnswerable = answerable.flatMap((item) =>
    item.retrievedTypes.map((type) => ({ type, expected: item.expectedDocumentType }))
  );
  const precisionAtK = retrievedForAnswerable.length
    ? retrievedForAnswerable.filter((item) => item.type === item.expected).length / retrievedForAnswerable.length
    : 1;
  const noAnswerRecall = noAnswer.length
    ? noAnswer.filter((item) => item.passed).length / noAnswer.length
    : 1;
  return {
    total: results.length,
    top1Accuracy,
    recallAtK,
    precisionAtK,
    noAnswerRecall,
    passed: results.filter((item) => item.passed).length,
    results
  };
}
