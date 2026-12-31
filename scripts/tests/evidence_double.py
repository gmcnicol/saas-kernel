"""Synthetic successful report fields for operator and release boundary tests only."""


def proofs(fields, pins, scenario=''):
    cases = ['cleanInstallAndSupportedPredecessorsMatchReviewedStorage', 'storageOnlyLifecycleHasNoUnverifiedEndpoint',
             'promotesPendingInputAndRetainsOnlyReferencesAfterErasure', 'staleInputIsRemovedWithoutHistory',
             'delayedWorkerRetryRechecksTheOriginalLineageBeforeAnySecondEffect',
             *(f'boundedDestinations()[{i}]' for i in range(1, 5))]
    fields.update({'verified-cases': len(cases), 'operation-proof.version': 2, 'semantic-index': pins['index'],
                   'authorisation.checksum': pins['policy'], 'semantic-pack.checksum': 'a' * 64})
    fields.update({f'verified-case.{i}': 'Contract#' + case for i, case in enumerate(cases)})
    for key, value in pins.items():
        if key in ('predecessors', 'lifecycle', 'export', 'erasure', 'downstream') or key.startswith(
                ('history.', 'scope.', 'events.', 'operations.')):
            fields['profile.' + key] = value
    if scenario == 'wrong-history' and 'history.1' in pins:
        fields['profile.history.1'] = 'other'
    routes = dict(route.rsplit(' ', 1) for route in pins['routes'].split(','))
    scoped = pins['schema'] == '2'
    if scoped:
        pairs = [(route, k.removeprefix('operations.')) for k, v in pins.items()
                 if k.startswith('operations.') for route in v.split(',')]
    else:
        pairs = [(route, action) for route in routes for action in pins if '.' in action]
    for i, (route, action) in enumerate(pairs):
        prefix = f'operation-proof.{i}.'
        for key in ('module', 'run', 'application', 'test-classpath', 'semantic-index', 'profile.id',
                    'profile.version', 'profile.sha256', 'profile.approval', 'profile.provenance'):
            fields[prefix + key] = fields[key]
        worker = route.startswith('POST ')
        scope = pins['owner.' + action].split('|')[0] if scoped else pins['projection']
        tables = pins['scope.' + scope if scoped else 'scope'].split(',')[:2 if worker else 1]
        fields[prefix + 'target'] = target = '[' + ', '.join(sorted(tables)) + ']'
        fields[prefix + 'mode'] = mode = 'accept-worker' if worker else 'present'
        fields[prefix + 'destination'] = 'HTTP:text/event-stream' if worker else 'HTTP:text/html'
        fields[prefix + 'expected'] = (
            'anonymous,tenant,actor,tenant-only,changed-authority,stale-source,stale-retry,obsolete-authority-retry,'
            'exact-output,no-extra-effects,replay,conflict,live-lease,reclaim,projection-rollback,retry,commit,audit,idempotent'
            if worker else 'anonymous,tenant,actor,stale-pack,stale-source,exact-output,no-extra-effects,fresh-bound-offer')
        fields[prefix + 'observed'] = '' if scenario == 'missing-checkpoint' else fields[prefix + 'expected']
        if scenario == 'short-proof':
            fields[prefix + 'expected'] = fields[prefix + 'observed'] = 'anonymous'
        for role in ('APPLICABILITY', 'HANDLER', 'PROJECTOR'):
            fields[prefix + role] = 'Implementation'
        if scoped:
            fields[prefix + 'scope'] = 'wrong' if scenario == 'wrong-scope' else scope
            events = pins['events.' + action].split(',')
            if scenario != 'missing-exact':
                fields['caller-proof.' + action] = (scope + '|' + ','.join(events)
                        + '|caller-exact|transaction,actor,rollback,commit,receipts,replay,conflict,queued-isolation,erasure')
            if scenario == 'missing-isolation':
                fields['caller-proof.' + action] = fields['caller-proof.' + action].replace('queued-isolation,', '')
            if scenario == 'wrong-event-order':
                events.reverse()
        else:
            events = ['Event']
        fields[prefix + 'case'] = '|'.join([route, routes[route] + '()', mode, action, scope, 'input', ','.join(events),
                                            'policy', 'callback', 'projector', 'a' * 64, pins['policy'], target])
        fields[prefix + 'outcome'] = 'unverified' if scenario == 'partial-operation' else 'passed'
