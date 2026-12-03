// The targets of a model of any type: copies of its server at other urls, the states a monitoring tool pushes, and
// what decides which target serves a call. Shared by the form of every type of model (`ModelKindsWithoutTargets`
// comes from the server: the kinds of each type that do not build their client on a base url)

// A target of a model: a copy of its server at another url, sharing its kind, token and options
class ProviderTargetItem extends Component {
  render() {
    const item = this.props.itemValue || {};
    return (
      React.createElement(Form, {
        flow: ['id', 'base_url', 'weight'],
        schema: {
          id: { type: 'string', props: { label: 'Id', placeholder: 'gpu-1', help: 'what the monitoring tool names this target with when it pushes its state' } },
          base_url: { type: 'string', props: { label: 'Base URL', placeholder: 'https://gpu-1.internal:8443/v1' } },
          weight: { type: 'number', props: { label: 'Weight', help: '0 takes the target out of the rotation without removing it' } },
        },
        value: { id: item.id || '', base_url: item.base_url || '', weight: (item.weight === undefined || item.weight === null) ? 1 : item.weight },
        onChange: (i) => {
          const weight = (i.weight === '' || i.weight === undefined || i.weight === null) ? 1 : Number(i.weight);
          this.props.value[this.props.idx] = { id: i.id, base_url: i.base_url, weight };
          this.props.onChange(this.props.value);
        }
      }, null)
    );
  }
}

// What decides the choice of a target on the node that answers: the pushed states, the circuits, the quotas.
// `path` is the segment of the states routes of the type of the model (`providers`), `label` what it is called
class ModelStatesView extends Component {

  state = { data: null, error: null, loading: false };

  componentDidMount() {
    this.load();
  }

  modelId = () => (this.props.rawValue || {}).id;

  label = () => this.props.label || 'provider';

  load = () => {
    const id = this.modelId();
    if (!id) return;
    this.setState({ loading: true });
    fetch(`/bo/api/proxy/api/extensions/cloud-apim/extensions/ai-extension/${this.props.path}/${id}/states`, {
      method: 'GET',
      credentials: 'include',
      headers: { Accept: 'application/json' },
    }).then(r => {
      if (r.status === 200) {
        return r.json().then(data => this.setState({ data, error: null, loading: false }));
      } else {
        this.setState({ data: null, error: r.status === 404 ? `save the ${this.label()} to see its state` : `error ${r.status}`, loading: false });
      }
    }).catch(e => this.setState({ data: null, error: e.message, loading: false }));
  };

  pushedLabel = (pushed) => {
    if (!pushed) return 'not pushed';
    const parts = [pushed.status + (pushed.stale ? ' (no state pushed)' : '')];
    if (pushed.load !== undefined && pushed.load !== null) parts.push(`load ${Math.round(pushed.load * 100)}%`);
    if (pushed.reason) parts.push(pushed.reason);
    if (pushed.expires_in !== undefined) parts.push(`expires in ${Math.round(pushed.expires_in / 1000)}s`);
    return parts.join(' - ');
  };

  render() {
    const label = this.label();
    const id = this.modelId() || ('$' + label.toUpperCase().replace(/ /g, '_') + '_ID');
    const curl = [
      `curl -X PUT 'https://otoroshi-api.oto.tools/api/extensions/cloud-apim/extensions/ai-extension/${this.props.path}/${id}/states' \\`,
      `  -u "$CLIENT_ID:$CLIENT_SECRET" -H 'Content-Type: application/json' \\`,
      `  -d '{"states":[{"target":"gpu-1","status":"saturated","load":0.97,"ttl":30000,"reason":"12 requests waiting"}]}'`,
    ].join('\n');
    const data = this.state.data;
    const cell = { padding: '4px 8px', borderBottom: '1px solid #555' };
    const usable = (u) => React.createElement('span', { style: { color: u ? '#2ecc71' : '#e74c3c', fontWeight: 'bold' } }, u ? 'yes' : 'no');
    return React.createElement('div', { className: 'row mb-3' },
      React.createElement('label', { className: 'col-xs-12 col-sm-2 col-form-label' }, 'Effective state'),
      React.createElement('div', { className: 'col-sm-10' },
        React.createElement('div', { style: { display: 'flex', alignItems: 'center', gap: 10, marginBottom: 10 } },
          React.createElement('button', { type: 'button', className: 'btn btn-sm btn-success', onClick: this.load, disabled: this.state.loading },
            React.createElement('i', { className: 'fas fa-sync' }), ' Refresh'),
          data ? React.createElement('span', { style: { opacity: 0.7 } }, `as seen by node ${data.node}`) : null,
          this.state.error ? React.createElement('span', { style: { color: '#e74c3c' } }, this.state.error) : null,
        ),
        data ? React.createElement('table', { style: { width: '100%', marginBottom: 10 } },
          React.createElement('thead', null, React.createElement('tr', null,
            ['', 'Base URL', 'Weight', 'Pushed state', 'Circuit', 'Quota', 'In flight', 'Usable'].map(h => React.createElement('th', { key: h, style: cell }, h)))),
          React.createElement('tbody', null,
            React.createElement('tr', { key: '@provider' },
              React.createElement('td', { style: cell }, React.createElement('b', null, `whole ${label}`)),
              React.createElement('td', { style: cell }, ''),
              React.createElement('td', { style: cell }, ''),
              React.createElement('td', { style: cell }, this.pushedLabel(data.provider.pushed)),
              React.createElement('td', { style: cell }, data.provider.circuit),
              React.createElement('td', { style: cell }, ''),
              React.createElement('td', { style: cell }, ''),
              React.createElement('td', { style: cell }, usable(data.provider.usable)),
            ),
            (data.targets || []).map(t => React.createElement('tr', { key: t.id },
              React.createElement('td', { style: cell }, t.id),
              React.createElement('td', { style: cell }, t.base_url),
              React.createElement('td', { style: cell }, String(t.weight)),
              React.createElement('td', { style: cell }, this.pushedLabel(t.pushed)),
              React.createElement('td', { style: cell }, t.circuit),
              React.createElement('td', { style: cell }, t.quota ? `${t.quota.kind} (HTTP ${t.quota.status})` : ''),
              React.createElement('td', { style: cell }, String(t.in_flight)),
              React.createElement('td', { style: cell }, usable(t.usable)),
            )),
          )
        ) : null,
        React.createElement('p', { style: { marginBottom: 4 } }, `A monitoring tool pushes the state of the targets with the admin api, with an admin api key allowed to write this ${label}:`),
        React.createElement('pre', { style: { whiteSpace: 'pre-wrap', backgroundColor: '#1e1e1e', color: '#ddd', padding: 10, borderRadius: 4 } }, curl),
      )
    );
  }
}

// a switch that is on until it is turned off: an absent value is the default, true. Read from the entity at `path`:
// the form gives a field its default value in place of `false`
class TrueByDefaultBooleanInput extends Component {
  render() {
    const BooleanInput = dependencies.Components.Inputs.BooleanInput;
    return React.createElement(BooleanInput, {
      label: this.props.label,
      help: this.props.help,
      disabled: this.props.disabled,
      value: _.get(this.props.rawValue || {}, this.props.path) !== false,
      onChange: (v) => this.props.onChange(v),
    });
  }
}

// a number shown with its default when it is not set: emptied or 0, it is not set, and the default applies
class NumberWithDefaultInput extends Component {
  render() {
    const NumberInput = dependencies.Components.Inputs.NumberInput;
    const value = this.props.value;
    return React.createElement(NumberInput, {
      label: this.props.label,
      help: this.props.help,
      suffix: this.props.suffix,
      disabled: this.props.disabled,
      value: (typeof value === 'number' && value > 0) ? value : this.props.defaultNumber,
      onChange: (n) => this.props.onChange(n > 0 ? n : undefined),
    });
  }
}

// whether the connection of a model has targets: a list, or a base url holding several urls
function connectionHasTargets(connection) {
  const c = connection || {};
  return (c.targets || []).length > 0 || String(c.base_url || '').indexOf(',') > -1;
}

// the fields of the targets of the connection at `prefix` (`connection` for a provider, `config.connection` for the
// other types of model)
function modelTargetsSchema(prefix) {
  return {
    [`${prefix}.targets`]: {
      type: 'array',
      props: {
        label: 'Targets',
        help: 'copies of the same server: each call goes to one of them, picked among those that can take it, and another one is tried when it fails. Only once every node of the cluster is up to date',
        defaultValue: { id: '', base_url: '', weight: 1 },
        component: ProviderTargetItem,
      }
    },
    [`${prefix}.targets_options.strategy`]: {
      type: 'select',
      props: {
        label: 'Targets strategy',
        possibleValues: [
          { label: 'Weighted round robin', value: 'round_robin' },
          { label: 'Weighted random', value: 'random' },
          { label: 'Least loaded', value: 'least_loaded' },
        ]
      },
    },
    [`${prefix}.targets_options.max_attempts`]: {
      type: NumberWithDefaultInput,
      props: { label: 'Max attempts', defaultNumber: 2, help: 'how many targets are tried at most for one call (2 by default), 1 never tries another one' },
    },
    [`${prefix}.targets_options.when_none_available`]: {
      type: 'select',
      props: {
        label: 'When no target is available',
        help: 'reject answers at once, so the fallback takes over when there is one. Try saturated still sends the call to a saturated target: slow, but answered',
        possibleValues: [
          { label: 'Reject (the fallback takes over)', value: 'reject' },
          { label: 'Try a saturated target', value: 'try_saturated' },
        ]
      },
    },
  };
}

// the circuits of the targets of a model of another type than text, which has no circuit of its own
function modelTargetsCircuitSchema(prefix) {
  const base = `${prefix}.targets_options.circuit_breaker`;
  return {
    [`${base}.enabled`]: {
      type: 'bool',
      props: {
        label: 'Circuit breaker',
        help: 'after a streak of failures the circuit of a target opens for a while: the target is skipped and another one answers',
      },
    },
    [`${base}.consecutive_failures`]: {
      type: NumberWithDefaultInput,
      props: { label: 'Consecutive failures', defaultNumber: 5, help: 'how many failures in a row open the circuit of a target (5 by default), a success in between starts the count again' },
    },
    [`${base}.cooldown`]: {
      type: NumberWithDefaultInput,
      props: { label: 'Cooldown', suffix: 'ms.', defaultNumber: 30000, help: 'how long an open circuit keeps the target aside (30 seconds by default). Then one call goes through: a success closes the circuit, a failure opens it again' },
    },
    [`${base}.open_on_quota`]: {
      type: TrueByDefaultBooleanInput,
      props: {
        path: `${base}.open_on_quota`,
        label: 'Open on quota refusal',
        help: 'a target that refuses a call on quota grounds will refuse the next ones: its circuit opens at once, until the moment it said to come back, whether the circuit breaker is enabled or not',
      },
    },
  };
}

// the pushed state of a model, and its effective state. `path` is the segment of the states routes of its type
function modelPushedStateSchema(path, label) {
  return {
    'pushed_state.enabled': {
      type: 'bool',
      props: {
        label: 'Accept pushed states',
        help: `a monitoring tool pushes the state of the targets of this ${label} (or of the ${label} itself): available, saturated, draining or down. Only available targets get calls`,
      },
    },
    'pushed_state.stale_as': {
      type: 'select',
      props: {
        label: 'Without a state',
        help: 'what a target is when its last state expired, or before any state was pushed',
        possibleValues: [
          { label: 'Available (traffic goes on if the monitoring tool stops)', value: 'available' },
          { label: 'Down', value: 'down' },
        ]
      },
    },
    'pushed_state.max_ttl': {
      type: 'number',
      props: { label: 'Max state ttl', suffix: 'ms.', help: 'the longest validity a pushed state can have (10 minutes by default)' },
    },
    model_states: {
      type: ModelStatesView,
      props: { path, label },
    },
  };
}

// The whole section of a model of another type than text, whose connection is at `config.connection`: its targets,
// their circuits and its pushed state
function modelTargetsFormSchema(path, label) {
  return {
    ...modelTargetsSchema('config.connection'),
    ...modelTargetsCircuitSchema('config.connection'),
    ...modelPushedStateSchema(path, label),
  };
}

// adds that section to the form flow of a model of another type than text, once its kind is chosen
function withModelTargetsFlow(flow, state, path) {
  const out = (flow || []).filter(i => !!i);
  if (!state || !state.provider) return out;
  const connection = ((state.config || {}).connection) || {};
  const supportsTargets = (ModelKindsWithoutTargets[path] || []).indexOf(state.provider) < 0;
  if (supportsTargets) {
    out.push('>>>Targets');
    out.push('config.connection.targets');
    if (connectionHasTargets(connection)) {
      out.push('config.connection.targets_options.strategy');
      out.push('config.connection.targets_options.max_attempts');
      out.push('config.connection.targets_options.when_none_available');
      out.push('config.connection.targets_options.circuit_breaker.enabled');
      if (((connection.targets_options || {}).circuit_breaker || {}).enabled) {
        out.push('config.connection.targets_options.circuit_breaker.consecutive_failures');
        out.push('config.connection.targets_options.circuit_breaker.cooldown');
      }
      out.push('config.connection.targets_options.circuit_breaker.open_on_quota');
    }
  }
  out.push('>>>Pushed state');
  out.push('pushed_state.enabled');
  if ((state.pushed_state || {}).enabled) {
    out.push('pushed_state.stale_as');
    out.push('pushed_state.max_ttl');
    out.push('model_states');
  }
  return out;
}

// The health check of an embedding, moderation or decision model: a probe that costs next to nothing (`probe` says
// what it sends), on a slow schedule, to find out an account has no credit left before the users do
function modelHealthcheckSchema(probe) {
  return {
    'healthcheck.enabled': {
      type: 'bool',
      props: {
        label: 'Credit healthcheck',
        help: `periodically send ${probe} to check the account still has credit, before your users find out. Each target is probed on its own`,
      },
    },
    'healthcheck.every': {
      type: NumberWithDefaultInput,
      props: { label: 'Healthcheck every', suffix: 'millis', defaultNumber: 300000, help: 'one minute minimum (5 minutes by default)' },
    },
    'healthcheck.prompt': {
      type: 'string',
      props: { label: 'Healthcheck input', placeholder: 'ping', help: 'what the probe sends' },
    },
    'healthcheck.model': {
      type: 'string',
      props: { label: 'Healthcheck model', placeholder: 'Default model of the model entity', help: 'the model the probe calls, its default model when empty' },
    },
  };
}

// adds the health check section to the form flow of a model, once its kind is chosen and is not one of `skippedKinds`
function withModelHealthcheckFlow(flow, state, skippedKinds) {
  const out = (flow || []).filter(i => !!i);
  if (!state || !state.provider || (skippedKinds || []).indexOf(state.provider) > -1) return out;
  out.push('>>>Healthcheck');
  out.push('healthcheck.enabled');
  if ((state.healthcheck || {}).enabled) {
    out.push('healthcheck.every');
    out.push('healthcheck.prompt');
    out.push('healthcheck.model');
  }
  return out;
}
